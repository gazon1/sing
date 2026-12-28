package com.singularity.todo.core.adk

import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.llm.contract.ToolDefinition
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The bridge between ADK's arguments and the app's tools.
 *
 * The bridge is the app's own: it turns the plain map ADK hands over into the JSON the
 * app's tools read, and it declares to ADK the tool the app wired. Both halves are checked
 * here, without a runner -- the runner is proved in the smoke test, where the whole path
 * is walked once.
 *
 * The arguments are the half that can go quietly wrong: a value that changes its shape on
 * the way -- a number that arrives as a string, a list that arrives as text -- reaches the
 * tool as something the tool reads wrongly, and the tool cannot tell, because the tool only
 * ever sees what it is given.
 */
@Tag("fast")
class AdkToolBridgeTest {
    /** A tool of the app's own shape: a name, a description and a schema of arguments. */
    private class SampleTool : AppTool {
        override val name: String = "echo_task"
        override val description: String = "Echoes the text it is given."
        override val definition: ToolDefinition =
            ToolDefinition(
                name = name,
                description = description,
                parametersJsonSchema =
                    """{"type":"object","properties":{"text":{"type":"string"},"count":{"type":"integer"}},"required":["text"]}""",
            )

        override suspend fun execute(arguments: kotlinx.serialization.json.JsonElement): String = "echoed"
    }

    /**
     * The bridge declares the tool the app wired.
     *
     * The name, the description and the schema are the app's own: the bridge translates
     * them and does not restate them. A bridge that named a tool of its own would send the
     * model a tool that does not exist.
     */
    @Test
    fun `the bridge declares the tool the app wired`() {
        val tool = SampleTool()

        val declaration = AdkToolBridge(tool).declaration()

        assertEquals(tool.name, declaration.name, "the bridge declares another name")
        assertEquals(tool.description, declaration.description, "the bridge declares another description")
        val properties =
            declaration.parameters
                ?.properties
                .orEmpty()
                .keys
        assertEquals(
            setOf("text", "count"),
            properties,
            "the schema the model reads is not the schema the tool accepts: $properties",
        )
        assertEquals(
            listOf("text"),
            declaration.parameters?.required,
            "the arguments the model is told are required are not the ones the tool requires",
        )
    }

    /**
     * The arguments of a call become the JSON the tool reads.
     *
     * Every shape a model's arguments can have, and what the tool reads for each of them.
     */
    @Test
    fun `the arguments of a call become the JSON the tool reads`() {
        val json =
            mapOf(
                "text" to "Buy milk",
                "count" to 3,
                "ratio" to 1.5,
                "done" to true,
                "tags" to listOf("chore", "errand"),
                "extra" to mapOf("key" to "value"),
                "nothing" to null,
            ).toJsonElement().jsonObject

        assertEquals("Buy milk", json["text"]?.jsonPrimitive?.contentOrNull)
        assertEquals(3L, json["count"]?.jsonPrimitive?.longOrNull, "a whole number must stay a number")
        assertEquals(1.5, json["ratio"]?.jsonPrimitive?.contentOrNull?.toDouble())
        assertEquals(true, json["done"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(2, json["tags"]?.let { (it as? kotlinx.serialization.json.JsonArray)?.size })
        assertEquals(
            "value",
            json["extra"]
                ?.jsonObject
                ?.get("key")
                ?.jsonPrimitive
                ?.contentOrNull,
        )
        assertEquals(JsonNull, json["nothing"], "a null argument must stay a null")
    }

    /**
     * A number that arrives as a double keeps its integral value.
     *
     * ADK decodes untyped numbers as doubles, so every whole number reaches the bridge as
     * one. A count that arrives as `3.0` and is written down as `3.0` is a count the tool
     * reads wrongly, and the model is told the number it sent.
     */
    @Test
    fun `a number that arrives as a double keeps its integral value`() {
        assertEquals(
            JsonPrimitive(3L),
            mapOf("count" to 3.0).toJsonElement().jsonObject["count"],
            "a whole number lost its shape on the way to the tool",
        )
        assertEquals(
            JsonPrimitive(1.5),
            mapOf("ratio" to 1.5).toJsonElement().jsonObject["ratio"],
            "a number with a fraction lost its value on the way to the tool",
        )
    }
}
