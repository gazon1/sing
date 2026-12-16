package com.singularity.todo.core.ai

import kotlinx.serialization.Contextual
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The schema a model reads before it calls a tool.
 *
 * The schema is derived from the serializer that decodes the arguments, so a schema
 * that lies and a decoder that disagrees are the same defect seen from two sides. These
 * tests pin the two halves together: what the schema promises, and what the tool then
 * accepts.
 *
 * The rules under test:
 *
 * - a property without a default is required, a property with one is optional;
 * - a nullable property may be null, and says so;
 * - an enum lists its values;
 * - a nested object keeps its own properties and required list;
 * - a list carries the schema of its items;
 * - a primitive is typed;
 * - an unknown field in the arguments is ignored, not fatal;
 * - a type that has no honest schema is refused rather than rendered as a lie.
 */
@Tag("fast")
class JsonSchemaTest {
    @Serializable
    enum class Colour {
        RED,
        GREEN,
    }

    @Serializable
    data class Nested(val label: String, val weight: Int = 1)

    @Serializable
    data class Arguments(
        val title: String,
        val count: Int,
        val ratio: Double,
        val done: Boolean,
        val colour: Colour,
        val note: String? = null,
        val tags: List<String> = emptyList(),
        val nested: Nested? = null,
        val optional: String = "default",
    )

    @Serializable
    data class Simple(val value: String = "")

    private fun schemaOf(serializer: KSerializer<*>): JsonObject =
        Json.parseToJsonElement(JsonSchema.of(serializer)).jsonObject

    private fun JsonObject.property(name: String): JsonObject =
        ((this["properties"] ?: error("the schema has no properties")) as JsonObject)[name]!!.jsonObject

    private fun JsonObject.required(): List<String> =
        this["required"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()

    @Test
    fun `a property without a default is required and one with a default is not`() {
        val schema = schemaOf(Arguments.serializer())

        assertEquals(
            listOf("title", "count", "ratio", "done", "colour"),
            schema.required(),
        )
        assertTrue("optional" !in schema.required(), "a defaulted property is optional")
        assertTrue("note" !in schema.required(), "a nullable property with a default is optional")
    }

    @Test
    fun `a primitive property is typed`() {
        val schema = schemaOf(Arguments.serializer())

        assertEquals(JsonPrimitive("string"), schema.property("title")["type"])
        assertEquals(JsonPrimitive("integer"), schema.property("count")["type"])
        assertEquals(JsonPrimitive("number"), schema.property("ratio")["type"])
        assertEquals(JsonPrimitive("boolean"), schema.property("done")["type"])
    }

    @Test
    fun `an enum lists its values`() {
        val property = schemaOf(Arguments.serializer()).property("colour")

        assertEquals(JsonPrimitive("string"), property["type"])
        assertEquals(
            listOf("RED", "GREEN"),
            property["enum"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `a nullable property may be null and says so`() {
        val property = schemaOf(Arguments.serializer()).property("note")

        val variants = property["anyOf"]!!.jsonArray.map { it.jsonObject }
        assertEquals(
            listOf(JsonPrimitive("null"), JsonPrimitive("string")),
            variants.map { it["type"] },
        )
    }

    @Test
    fun `a list carries the schema of its items`() {
        val property = schemaOf(Arguments.serializer()).property("tags")

        assertEquals(JsonPrimitive("array"), property["type"])
        assertEquals(JsonPrimitive("string"), property["items"]!!.jsonObject["type"])
    }

    @Test
    fun `a nested object keeps its own properties and required list`() {
        val variants = schemaOf(Arguments.serializer()).property("nested")["anyOf"]!!.jsonArray
        val nested = variants.map { it.jsonObject }.first { it["type"] == JsonPrimitive("object") }

        assertEquals(JsonPrimitive("object"), nested["type"])
        val properties = nested["properties"]!!.jsonObject
        assertEquals(JsonPrimitive("string"), properties["label"]!!.jsonObject["type"])
        assertEquals(
            listOf("label"),
            nested["required"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `a field the model invented is ignored rather than fatal`() {
        val decoded =
            ToolJson.decodeFromJsonElement(
                Simple.serializer(),
                ToolJson.parseToJsonElement("""{"value":"kept","invented":42}"""),
            )

        assertEquals(Simple("kept"), decoded)
    }

    @Test
    fun `a type with no honest schema is refused instead of rendered`() {
        @Serializable
        data class Open(
            @Contextual val anything: Any,
        )

        val failure = assertFailsWith<IllegalArgumentException> { JsonSchema.of(Open.serializer()) }

        assertTrue(
            failure.message!!.contains("cannot be rendered"),
            "the failure says what cannot be rendered: ${failure.message}",
        )
        assertTrue(
            failure.message!!.contains("CONTEXTUAL"),
            "the failure names the kind of the type that cannot be rendered: ${failure.message}",
        )
    }

    @Test
    fun `a tool's schema is the schema of its own serializer`() {
        val tool =
            object : JsonTool<Arguments>(Arguments.serializer(), "args", "Takes arguments.") {
                override suspend fun execute(args: Arguments): String = args.title
            }

        val schema = Json.parseToJsonElement(tool.definition.parametersJsonSchema).jsonObject

        assertEquals(schemaOf(Arguments.serializer()), schema)
        assertEquals("args", tool.definition.name)
        assertEquals("Takes arguments.", tool.definition.description)
    }
}
