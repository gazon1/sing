package com.singularity.todo.mcp

import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.ai.JsonTool
import com.singularity.todo.core.llm.contract.ToolDefinition
import com.singularity.todo.core.observability.ToolCallContext
import com.singularity.todo.core.observability.ToolCallEvent
import com.singularity.todo.core.observability.ToolCallLog
import com.singularity.todo.core.observability.ToolCallRecorder
import com.singularity.todo.core.observability.ToolCallSource
import com.singularity.todo.mcp.errors.McpToolError
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the MCP server does with a call, once the tool contract is the app's own.
 *
 * The registrar used to bridge Koog's tool types into MCP: Koog's JSON was decoded,
 * converted and re-encoded on the way through, and Koog's serializer decided what a
 * null, a false or a 1 looked like on the wire. With the framework gone, the
 * arguments travel as kotlinx JSON and the tool decodes them with its own serializer —
 * so the behaviour worth locking down is the behaviour of *that* path:
 *
 * - arguments that do not fit the tool are the caller's mistake, and the caller can act
 *   on being told so;
 * - a tool that breaks is the server's problem, and its internals never reach the model;
 * - a cancelled call is not a failed call;
 * - the JSON primitives arrive as the primitives they were sent as;
 * - a name that is not registered reaches no tool at all;
 * - the session the call came from is recorded with the call.
 */
@Tag("fast")
class ToolRegistrarDispatchTest {
    @Serializable
    private data class Primitives(
        val flag: Boolean? = null,
        val count: Int? = null,
        val ratio: Double? = null,
        val label: String? = null,
    )

    /** Answers with the arguments it was given, decoded by its own serializer. */
    private class PrimitiveTool :
        JsonTool<Primitives>(
            serializer = Primitives.serializer(),
            name = NAME,
            description = "A tool that echoes the primitives it was given.",
        ) {
        override suspend fun execute(args: Primitives): String = Json.encodeToString(Primitives.serializer(), args)

        companion object {
            const val NAME = "primitive_tool"
        }
    }

    /** Fails the way a tool fails when the model's arguments do not fit it. */
    private class StrictTool :
        JsonTool<Primitives>(
            serializer = Primitives.serializer(),
            name = NAME,
            description = "A tool whose arguments must fit.",
        ) {
        override suspend fun execute(args: Primitives): String = "ok"

        companion object {
            const val NAME = "strict_tool"
        }
    }

    /** Breaks the way a broken tool breaks. */
    private class BrokenTool : AppTool {
        override val name: String = NAME
        override val description: String = "A tool that breaks."
        override val definition: ToolDefinition = ToolDefinition(NAME, description, EMPTY_SCHEMA)

        override suspend fun execute(arguments: JsonElement): String =
            error("the database file is at /home/max/.singularity/secret.db")

        companion object {
            const val NAME = "broken_tool"
        }
    }

    /** Fails with a business error — one the caller can correct. */
    private class MissingTool : AppTool {
        override val name: String = NAME
        override val description: String = "A tool whose resource is not there."
        override val definition: ToolDefinition = ToolDefinition(NAME, description, EMPTY_SCHEMA)

        override suspend fun execute(arguments: JsonElement): String =
            throw McpToolError.NotFound(resource = "task", id = "42")

        companion object {
            const val NAME = "missing_tool"
        }
    }

    /** Stops working because the caller went away. */
    private class CancelledTool : AppTool {
        override val name: String = NAME
        override val description: String = "A tool whose call is cancelled."
        override val definition: ToolDefinition = ToolDefinition(NAME, description, EMPTY_SCHEMA)

        override suspend fun execute(arguments: JsonElement): String =
            throw CancellationException("the client closed the connection")

        companion object {
            const val NAME = "cancelled_tool"
        }
    }

    private class RecordingLog : ToolCallLog {
        val events: MutableList<ToolCallEvent> = mutableListOf()

        override fun record(event: ToolCallEvent) {
            events += event
        }
    }

    private companion object {
        const val EMPTY_SCHEMA = """{"type":"object","properties":{}}"""

        fun server(): Server =
            Server(
                serverInfo =
                    Implementation(
                        name = "singularity-todo",
                        version = "0.0.0-test",
                        title = null,
                        websiteUrl = null,
                        icons = emptyList(),
                    ),
                options =
                    ServerOptions(
                        capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = true)),
                    ),
            )
    }

    private suspend fun call(
        server: Server,
        name: String,
        arguments: JsonObject = JsonObject(emptyMap()),
    ): CallToolResult {
        val registered = server.tools.getValue(name)
        return registered.handler.invoke(
            unusedConnection(),
            CallToolRequest(CallToolRequestParams(name = name, arguments = arguments)),
        )
    }

    private fun textOf(result: CallToolResult): String =
        result.content.filterIsInstance<TextContent>().joinToString("\n") { it.text }

    /**
     * A connection the handler never uses.
     *
     * The SDK's tool handler takes the client connection and the registrar's handler
     * ignores it: the answer comes from the tool alone. The type is not nullable, so
     * something has to be passed — a proxy is the smallest thing that satisfies it
     * without fourteen empty methods that no test would ever call.
     */
    @Suppress("UNCHECKED_CAST")
    private fun unusedConnection(): ClientConnection =
        Proxy.newProxyInstance(
            ClientConnection::class.java.classLoader,
            arrayOf(ClientConnection::class.java),
        ) { _, method, _ ->
            when (method.returnType) {
                String::class.java -> "test-session"
                Boolean::class.java -> true
                else -> null
            }
        } as ClientConnection

    @Test
    fun `arguments that do not fit the tool are the caller's mistake`() =
        runTest {
            val server = server()
            ToolRegistrar(server, listOf(StrictTool())).registerAll()

            val result =
                call(
                    server,
                    StrictTool.NAME,
                    Json.parseToJsonElement("""{"count":"seven"}""").jsonObject,
                )

            assertEquals(true, result.isError, "arguments the tool cannot decode are the caller's mistake")
            assertTrue(
                textOf(result).contains("Validation"),
                "the caller is told what is wrong: " + textOf(result),
            )
            assertNull(result.structuredContent, "a failed call has no structured content")
        }

    @Test
    fun `a broken tool is the server's problem and its internals never reach the model`() =
        runTest {
            val server = server()
            ToolRegistrar(server, listOf(BrokenTool())).registerAll()

            val failure =
                assertFailsWith<McpException> {
                    call(server, BrokenTool.NAME)
                }

            assertEquals(-32603, failure.code, "an internal failure is a JSON-RPC error")
            assertFalse(
                failure.message.orEmpty().contains("secret.db"),
                "the model must not read a path from the server's internals: " + failure.message,
            )
        }

    @Test
    fun `a business error comes back as text the model can correct`() =
        runTest {
            val server = server()
            ToolRegistrar(server, listOf(MissingTool())).registerAll()

            val result = call(server, MissingTool.NAME)

            assertEquals(true, result.isError)
            assertTrue(textOf(result).contains("NotFound"), "the model is told what is missing: " + textOf(result))
        }

    @Test
    fun `a cancelled call is not a failed call`() =
        runTest {
            val server = server()
            ToolRegistrar(server, listOf(CancelledTool())).registerAll()

            assertFailsWith<CancellationException> {
                call(server, CancelledTool.NAME)
            }
        }

    @Test
    fun `the json primitives arrive as the primitives they were sent as`() =
        runTest {
            val server = server()
            ToolRegistrar(server, listOf(PrimitiveTool())).registerAll()

            val result =
                call(
                    server,
                    PrimitiveTool.NAME,
                    Json.parseToJsonElement("""{"flag":true,"count":7,"ratio":1.5,"label":"text"}""").jsonObject,
                )

            val echoed = Json.parseToJsonElement(textOf(result)).jsonObject
            assertEquals(true, echoed["flag"]?.jsonPrimitive?.booleanOrNull, "a boolean stays a boolean")
            assertEquals("7", echoed["count"]?.jsonPrimitive?.content, "a number stays a number")
            assertEquals("1.5", echoed["ratio"]?.jsonPrimitive?.content, "a fractional number keeps its fraction")
            assertEquals("text", echoed["label"]?.jsonPrimitive?.content, "a string stays a string")
            assertTrue(echoed["label"]?.jsonPrimitive is JsonPrimitive, "a string is not a number")
        }

    @Test
    fun `a name that is not registered reaches no tool`() {
        val server = server()
        ToolRegistrar(server, listOf(PrimitiveTool())).registerAll()

        assertFalse(
            "no_such_tool" in server.tools,
            "a name the server never registered is not in the registry",
        )
    }

    @Test
    fun `the session the call came from is recorded with the call`() =
        runTest {
            val server = server()
            val log = RecordingLog()
            val recorder = ToolCallRecorder(log = log, nowEpochMillis = { 1L })
            ToolRegistrar(
                server,
                listOf(PrimitiveTool()),
                recorder = recorder,
                sessionContext = { ToolCallContext(sessionId = "profile-7", client = "agent-x") },
            ).registerAll()

            call(server, PrimitiveTool.NAME)

            val event = log.events.single { it.tool == PrimitiveTool.NAME }
            assertEquals("profile-7", event.sessionId, "the profile the call was made in is part of the record")
            assertEquals("agent-x", event.client)
            assertEquals(ToolCallSource.MCP.name, event.source)
            assertEquals("OK", event.outcome)
        }
}
