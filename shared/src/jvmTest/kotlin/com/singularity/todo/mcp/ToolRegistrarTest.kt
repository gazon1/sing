package com.singularity.todo.mcp

import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.llm.contract.ToolDefinition
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.serialization.json.JsonElement
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The kill switch, at the place where it is applied.
 *
 * The in-app agent has honoured these flags since the flags existed; the MCP server did
 * not, so the same switch meant two different things depending on who was asking. The
 * rule now lives in one place — [com.singularity.todo.core.ai.filterTools] — and the
 * server applies it *before* registering, so a disabled tool is not in the list at all.
 *
 * That last part is the property worth testing: a tool that is filtered out but still
 * registered would still cost the agent its schema, and it would still be callable.
 */
@Tag("fast")
class ToolRegistrarTest {
    private class EnabledTool : AppTool {
        override val name: String = NAME
        override val description: String = DESCRIPTION
        override val definition: ToolDefinition = ToolDefinition(NAME, DESCRIPTION, EMPTY_SCHEMA)

        override suspend fun execute(arguments: JsonElement): String = "{}"

        companion object {
            const val NAME = "enabled_tool"
            const val DESCRIPTION = "A tool that is switched on."
        }
    }

    private class DisabledTool : AppTool {
        override val name: String = NAME
        override val description: String = DESCRIPTION
        override val definition: ToolDefinition = ToolDefinition(NAME, DESCRIPTION, EMPTY_SCHEMA)

        override suspend fun execute(arguments: JsonElement): String = "{}"

        companion object {
            const val NAME = "disabled_tool"
            const val DESCRIPTION = "A tool that is switched off."
        }
    }

    /** A tool whose schema and arguments have come apart. */
    private class BrokenSchemaTool : AppTool {
        override val name: String = NAME
        override val description: String = DESCRIPTION
        override val definition: ToolDefinition = ToolDefinition(NAME, DESCRIPTION, "{ this is not json")

        override suspend fun execute(arguments: JsonElement): String = "{}"

        companion object {
            const val NAME = "broken_tool"
            const val DESCRIPTION = "A tool whose schema cannot be read."
        }
    }

    /**
     * The tool list is passed in, so this test needs no container at all.
     *
     * An earlier version started and stopped the *global* Koin context per test, which
     * is a race: the JVM runs these tests in parallel, and one test's `stopKoin()`
     * pulled the graph out from under another test's registrar. A registrar that
     * resolves its own dependencies cannot be tested without that kind of shared state.
     */
    private fun tools(): List<AppTool> = listOf(EnabledTool(), DisabledTool())

    private companion object {
        const val EMPTY_SCHEMA = "{\"type\":\"object\",\"properties\":{}}"
    }

    private fun server(): Server =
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

    @Test
    fun `a disabled tool is never registered`() {
        val server = server()

        ToolRegistrar(server, tools(), toolFlags = mapOf(DisabledTool.NAME to false)).registerAll()

        assertTrue(EnabledTool.NAME in server.tools, "the enabled tool must be registered")
        assertFalse(
            DisabledTool.NAME in server.tools,
            "a disabled tool must not be registered: it would still cost the agent its " +
                "schema, and it would still be callable",
        )
    }

    @Test
    fun `a tool with no flag is enabled`() {
        val registrar = ToolRegistrar(server(), tools())

        assertEquals(2, registrar.snapshot.registered.size)
        assertEquals(0, registrar.snapshot.disabled.size)
    }

    @Test
    fun `the snapshot names what was disabled`() {
        val registrar = ToolRegistrar(server(), tools(), toolFlags = mapOf(DisabledTool.NAME to false))

        assertEquals(listOf(EnabledTool.NAME), registrar.snapshot.registered.map { it.name })
        assertEquals(listOf(DisabledTool.NAME), registrar.snapshot.disabled.map { it.name })
    }

    @Test
    fun `the snapshot reports the configuration it applied`() {
        val registrar = ToolRegistrar(server(), tools(), toolFlags = mapOf(DisabledTool.NAME to false))

        assertEquals(
            ConfigurationStatus.UNAVAILABLE,
            registrar.snapshot.configurationStatus,
            "a registrar built without a configuration must say so rather than look current",
        )
    }

    @Test
    fun `a flag that names no tool is reported, not dropped`() {
        val registrar = ToolRegistrar(server(), tools(), toolFlags = mapOf("no_such_tool" to false))

        assertEquals(
            listOf("no_such_tool"),
            registrar.snapshot.unmatchedFlags,
            "a flag that switched nothing off must be visible: the operator who set it " +
                "believes the tool is off, and it is not",
        )
        assertEquals(
            2,
            registrar.snapshot.registered.size,
            "an unmatched flag must not remove a tool that has no flag of its own",
        )
    }

    @Test
    fun `a flag that names a tool is not reported as unmatched`() {
        val registrar = ToolRegistrar(server(), tools(), toolFlags = mapOf(DisabledTool.NAME to false))

        assertEquals(
            emptyList(),
            registrar.snapshot.unmatchedFlags,
            "a flag that named a real tool matched it, whether or not it disabled it",
        )
    }

    @Test
    fun `a tool whose schema cannot be read is not registered`() {
        val server = server()

        // The schema is derived from the serializer that decodes the arguments, so a
        // schema that does not parse is a broken internal contract. Registering the
        // tool as one that takes no arguments would be a lie the model would believe.
        val failure = assertFailsWith<IllegalStateException> { ToolRegistrar(server, listOf(BrokenSchemaTool())) }

        assertTrue(
            failure.message.orEmpty().contains(BrokenSchemaTool.NAME),
            "the failure names the tool it is about: ${failure.message}",
        )
        assertFalse(
            BrokenSchemaTool.NAME in server.tools,
            "a tool whose schema cannot be read must not be registered",
        )
    }
}
