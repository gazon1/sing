package com.singularity.todo.core.ai

import kotlinx.serialization.Contextual
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.serializer
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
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

    @Serializable
    data class StringKeyed(val values: Map<String, String> = emptyMap())

    @Serializable
    data class IntKeyed(val values: Map<Int, String> = emptyMap())

    @Serializable
    data class EnumKeyed(val values: Map<Colour, String> = emptyMap())

    @Serializable
    data class StructuredKey(val part: String)

    @Serializable
    data class StructuredKeyed(val values: Map<StructuredKey, String> = emptyMap())

    @Serializable
    data class NullableKeyed(val values: Map<String?, String> = emptyMap())

    @Serializable
    data class NullableValued(val values: Map<String, String?> = emptyMap())

    @Serializable
    data class NestedMap(val values: Map<String, Map<String, Int>> = emptyMap())

    @Serializable
    data class ByteArgs(val value: Byte)

    @Serializable
    data class ShortArgs(val value: Short)

    @Serializable
    data class IntArgs(val value: Int)

    @Serializable
    data class LongArgs(val value: Long)

    @Serializable
    data class CharArgs(val value: Char)

    @Serializable
    data class NullableByteArgs(val value: Byte? = null)

    private fun schemaOf(serializer: KSerializer<*>): JsonObject =
        Json.parseToJsonElement(JsonSchema.of(serializer)).jsonObject

    private fun JsonObject.property(name: String): JsonObject =
        ((this["properties"] ?: error("the schema has no properties")) as JsonObject)[name]!!.jsonObject

    private fun JsonObject.required(): List<String> =
        this["required"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()

    private inline fun <reified T> decode(raw: String): T =
        ToolJson.decodeFromJsonElement(serializer(), Json.parseToJsonElement(raw))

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

    @Test
    fun `a map with a string key is an object whose values are described`() {
        val property = schemaOf(StringKeyed.serializer()).property("values")

        assertEquals(JsonPrimitive("object"), property["type"])
        assertEquals(
            JsonPrimitive("string"),
            property["additionalProperties"]!!.jsonObject["type"],
        )
    }

    @Test
    fun `a map with an integer key is an object the reader can decode`() {
        val property = schemaOf(IntKeyed.serializer()).property("values")

        assertEquals(JsonPrimitive("object"), property["type"])
        assertEquals(
            JsonPrimitive("string"),
            property["additionalProperties"]!!.jsonObject["type"],
        )
        val decoded =
            ToolJson.decodeFromString(IntKeyed.serializer(), """{"values":{"7":"seven"}}""")
        assertEquals(mapOf(7 to "seven"), decoded.values)
    }

    @Test
    fun `a map with an enum key is an object the reader can decode`() {
        val property = schemaOf(EnumKeyed.serializer()).property("values")

        assertEquals(JsonPrimitive("object"), property["type"])
        val decoded =
            ToolJson.decodeFromString(EnumKeyed.serializer(), """{"values":{"RED":"warm"}}""")
        assertEquals(mapOf(Colour.RED to "warm"), decoded.values)
    }

    @Test
    fun `a map with a structured key is refused instead of rendered`() {
        val failure =
            assertFailsWith<IllegalArgumentException> { JsonSchema.of(StructuredKeyed.serializer()) }

        assertTrue(
            failure.message!!.contains("StructuredKey"),
            "the failure names the key type that cannot be a JSON object key: ${failure.message}",
        )
    }

    @Test
    fun `a map with a nullable key is refused instead of rendered`() {
        val failure =
            assertFailsWith<IllegalArgumentException> { JsonSchema.of(NullableKeyed.serializer()) }

        assertTrue(
            failure.message!!.contains("non-nullable"),
            "the failure says the key must not be nullable: ${failure.message}",
        )
    }

    @Test
    fun `a map with nullable values says a value may be null`() {
        val property = schemaOf(NullableValued.serializer()).property("values")

        val variants = property["additionalProperties"]!!.jsonObject["anyOf"]!!.jsonArray.map { it.jsonObject }
        assertEquals(
            listOf(JsonPrimitive("null"), JsonPrimitive("string")),
            variants.map { it["type"] },
        )
    }

    @Test
    fun `a nested map is described as an object of objects`() {
        val property = schemaOf(NestedMap.serializer()).property("values")

        val inner = property["additionalProperties"]!!.jsonObject
        assertEquals(JsonPrimitive("object"), inner["type"])
        assertEquals(
            JsonPrimitive("integer"),
            inner["additionalProperties"]!!.jsonObject["type"],
        )
    }

    @Test
    fun `a byte is an integer within the range of a byte`() {
        val property = schemaOf(ByteArgs.serializer()).property("value")

        assertEquals(JsonPrimitive("integer"), property["type"])
        assertEquals("-128", property["minimum"]!!.jsonPrimitive.content)
        assertEquals("127", property["maximum"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a short is an integer within the range of a short`() {
        val property = schemaOf(ShortArgs.serializer()).property("value")

        assertEquals(JsonPrimitive("integer"), property["type"])
        assertEquals("-32768", property["minimum"]!!.jsonPrimitive.content)
        assertEquals("32767", property["maximum"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an int is an integer within the range of an int`() {
        val property = schemaOf(IntArgs.serializer()).property("value")

        assertEquals(JsonPrimitive("integer"), property["type"])
        assertEquals("-2147483648", property["minimum"]!!.jsonPrimitive.content)
        assertEquals("2147483647", property["maximum"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a long is an integer within the range of a long`() {
        val property = schemaOf(LongArgs.serializer()).property("value")

        assertEquals(JsonPrimitive("integer"), property["type"])
        assertEquals(
            "-9223372036854775808",
            property["minimum"]!!.jsonPrimitive.content,
            "the bound of a long keeps every digit",
        )
        assertEquals("9223372036854775807", property["maximum"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a char is a string of exactly one character`() {
        val property = schemaOf(CharArgs.serializer()).property("value")

        assertEquals(JsonPrimitive("string"), property["type"])
        assertEquals("1", property["minLength"]!!.jsonPrimitive.content)
        assertEquals("1", property["maxLength"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the values at the edges of a range are read and the ones beyond are refused`() {
        assertEquals((-128).toByte(), decode<Byte>("-128"))
        assertEquals(127.toByte(), decode<Byte>("127"))
        assertFailsWith<SerializationException> { decode<Byte>("-129") }
        assertFailsWith<SerializationException> { decode<Byte>("128") }

        assertEquals((-32768).toShort(), decode<Short>("-32768"))
        assertEquals(32767.toShort(), decode<Short>("32767"))
        assertFailsWith<SerializationException> { decode<Short>("-32769") }
        assertFailsWith<SerializationException> { decode<Short>("32768") }

        assertEquals(-2147483648, decode<Int>("-2147483648"))
        assertEquals(2147483647, decode<Int>("2147483647"))
        assertFailsWith<SerializationException> { decode<Int>("-2147483649") }
        assertFailsWith<SerializationException> { decode<Int>("2147483648") }

        assertEquals(Long.MIN_VALUE, decode<Long>("-9223372036854775808"))
        assertEquals(Long.MAX_VALUE, decode<Long>("9223372036854775807"))
        assertFailsWith<SerializationException> { decode<Long>("-9223372036854775809") }
        assertFailsWith<SerializationException> { decode<Long>("9223372036854775808") }
    }

    @Test
    fun `a char of one character is read and a longer one is refused`() {
        assertEquals('c', decode<Char>("\"c\""))
        assertFailsWith<SerializationException> { decode<Char>("\"ab\"") }
        assertFailsWith<NoSuchElementException> { decode<Char>("\"\"") }
    }

    @Test
    fun `a nullable number keeps null and its bounds`() {
        val variants =
            schemaOf(
                NullableByteArgs.serializer(),
            ).property("value")["anyOf"]!!.jsonArray.map { it.jsonObject }
        val number = variants.first { it["type"] == JsonPrimitive("integer") }

        assertEquals(JsonPrimitive("null"), variants.first { it["type"] == JsonPrimitive("null") }["type"])
        assertEquals("-128", number["minimum"]!!.jsonPrimitive.content)
        assertEquals("127", number["maximum"]!!.jsonPrimitive.content)

        assertNull(decode<Byte?>("null"))
        assertEquals(127.toByte(), decode<Byte?>("127"))
        assertFailsWith<SerializationException> { decode<Byte?>("128") }
    }
}
