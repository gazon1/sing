package com.singularity.todo.spike.adk

import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The app's own JSON Schema, and ADK's schema, and whether the first survives the crossing.
 *
 * The app derives a tool's schema from the serializer that decodes the tool's arguments, so the
 * schema carries every constraint the serializer enforces — a nullable value as `anyOf`, a map as
 * `additionalProperties`, the bounds of an integer, the values of an enum. A model that is shown a
 * schema without those constraints is promised a call the tool cannot accept.
 *
 * So the question is whether ADK's schema can carry them. The current release can: it has `anyOf`,
 * `additionalProperties`, `minimum`/`maximum`, `minLength`/`maxLength`, `format` and `default`.
 * (The line's earlier releases could not — ADK 0.2.0's schema had a type, properties, items, a
 * required list, a description and an enum, and nothing else, so every constraint above was dropped
 * on the way in. The report records both, because the difference is a fact about the release.)
 *
 * The schema below is written in the shape the app's own generator produces — `JsonSchema.of` is
 * what emits it, and the real tools' schemas are asserted to cross whole in
 * `AdkSpikeRealToolsTest`.
 */
@Tag("fast")
class AdkSpikeSchemaTest {
    private val appSchema =
        """{
           |  "type": "object",
           |  "properties": {
           |    "count": {"type": "integer", "minimum": -2147483648, "maximum": 2147483647},
           |    "note": {"anyOf": [{"type": "null"}, {"type": "string"}]},
           |    "labels": {"type": "object", "additionalProperties": {"type": "string"}},
           |    "level": {"type": "string", "enum": ["LOW", "HIGH"]},
           |    "tags": {"type": "array", "items": {"type": "string"}}
           |  },
           |  "required": ["count", "labels", "level", "tags"]
           |}
        """.trimMargin()

    @Test
    fun `the app's own schema is carried into ADK whole`() {
        val adk = assertNotNull(AdkSchemaBridge.toAdkSchema(appSchema), "the schema did not cross")

        assertEquals(Type.OBJECT, adk.type)

        val properties = assertNotNull(adk.properties)
        assertEquals(
            setOf("count", "note", "labels", "level", "tags"),
            properties.keys,
            "a property was lost on the way in",
        )
        assertEquals(listOf("count", "labels", "level", "tags"), adk.required)

        // A nullable value keeps its `anyOf`, with the null branch among the branches.
        val note = assertNotNull(properties["note"])
        val branches = assertNotNull(note.anyOf, "a nullable argument lost its anyOf: $note")
        assertTrue(
            branches.any { it.type == Type.NULL },
            "the null branch of a nullable argument was lost: $branches",
        )

        // A map keeps the schema of its values.
        val labels = assertNotNull(properties["labels"])
        val values = assertNotNull(labels.additionalProperties as? Schema)
        assertEquals(Type.STRING, values.type, "a map lost the schema of its values")

        // An integer keeps the bounds the serializer enforces.
        val count = assertNotNull(properties["count"])
        assertEquals(Type.INTEGER, count.type)
        assertEquals(-2147483648.0, count.minimum)
        assertEquals(2147483647.0, count.maximum)

        // An enum keeps its values, and a list keeps the schema of its items.
        assertEquals(listOf("LOW", "HIGH"), assertNotNull(properties["level"]).enum)
        val items = assertNotNull(assertNotNull(properties["tags"]).items)
        assertEquals(Type.STRING, items.type)
    }

    @Test
    fun `a schema that crossed comes back with the same constraints`() {
        val adk = assertNotNull(AdkSchemaBridge.toAdkSchema(appSchema))
        val back = AdkSchemaBridge.toJsonSchema(adk)

        // The crossing is not a one-way street: the app's own transport speaks JSON Schema, and
        // the schema ADK hands back has to be the schema it was given.
        assertTrue(back.contains("\"anyOf\""), "the nullable argument did not come back: $back")
        assertTrue(
            back.contains("\"additionalProperties\""),
            "the map did not come back: $back",
        )
        assertTrue(back.contains("\"enum\""), "the enum did not come back: $back")
        assertTrue(back.contains("\"minimum\""), "the bounds did not come back: $back")
        assertTrue(back.contains("\"required\""), "the required list did not come back: $back")
    }
}
