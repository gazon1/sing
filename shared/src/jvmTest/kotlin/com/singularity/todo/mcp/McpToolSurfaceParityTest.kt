package com.singularity.todo.mcp

import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.di.coreLoggingModule
import com.singularity.todo.core.di.domainModule
import com.singularity.todo.core.di.jvmPlatformModule
import com.singularity.todo.feature.ai.McpToolCatalog
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.mcp.schema.AppToolSchema
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.dsl.koinApplication
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The toolbox the MCP server exposes is the toolbox the catalogue declares.
 *
 * Three lists describe the same thing: the catalogue (which tools exist, what
 * domain they belong to, whether they write), the DI list (which tools are
 * wired) and the registrar (which tools the client is told about). The
 * registrar used to be a Koog-to-MCP adapter, so nothing said the three had to
 * agree — and a client that asks for a tool the server never registered gets
 * an error at call time, in front of a user, rather than a red build.
 *
 * The check runs on the wired list, not on a hand-written copy: the DI list is
 * the only one of the three that cannot be read by a parser, so it is the one
 * that has to be resolved.
 *
 * The comparison is in both directions. A tool the catalogue declares and the
 * server does not expose is a tool the client cannot call; a tool the server
 * exposes and the catalogue does not declare is a tool nobody documented and
 * nothing classified.
 */
@Tag("fast")
class McpToolSurfaceParityTest {
    @Test
    fun `the exposed toolbox is the declared toolbox, in both directions`() {
        withWiredTools { tools ->
            val server = server()
            val registrar = ToolRegistrar(server, tools)
            registrar.registerAll()

            val exposed = server.tools.keys.sorted()
            val declared = McpToolCatalog.catalog.map { it.name }.sorted()

            assertEquals(
                declared,
                exposed,
                "the tools the server exposes and the tools the catalogue declares " +
                    "disagree: a declared tool that is not exposed cannot be called, and an " +
                    "exposed tool that is not declared is documented nowhere",
            )
            assertEquals(
                exposed.size,
                exposed.distinct().size,
                "two exposed tools answer to the same name; the second one wins silently",
            )
        }
    }

    @Test
    fun `the metadata the client reads is the metadata the catalogue declares`() {
        withWiredTools { tools ->
            val registrar = ToolRegistrar(server(), tools)

            for (entry in McpToolCatalog.catalog) {
                val reported = registrar.snapshot.registered.firstOrNull { it.name == entry.name }
                assertNotNull(reported, "the catalogue declares " + entry.name + " and the server does not expose it")

                val annotations = entry.annotations
                assertEquals(annotations.readOnlyHint, reported.readOnly, entry.name + " disagrees about reading")
                assertEquals(
                    annotations.destructiveHint,
                    reported.destructive,
                    entry.name + " disagrees about destroying",
                )
                assertEquals(annotations.idempotentHint, reported.idempotent, entry.name + " disagrees about repeating")
                assertEquals(entry.domain, reported.domain, entry.name + " disagrees about its domain")
            }
        }
    }

    @Test
    fun `the schema the client reads is the schema the model request carries`() {
        withWiredTools { tools ->
            val server = server()
            ToolRegistrar(server, tools).registerAll()

            for (tool in tools) {
                val registered = server.tools[tool.name]
                assertNotNull(registered, tool.name + " is wired but not exposed")

                val declared = AppToolSchema.parameters(tool.definition)
                val properties = declared["properties"] as? JsonObject ?: JsonObject(emptyMap())

                assertEquals(
                    properties,
                    registered.tool.inputSchema.properties,
                    tool.name + " is described to the client with a different schema than the " +
                        "one the model request carries",
                )
                assertEquals(
                    AppToolSchema.requiredParameters(tool.definition),
                    registered.tool.inputSchema.required
                        .orEmpty(),
                    tool.name + " tells the client a different list of required arguments",
                )
            }
        }
    }

    @Test
    fun `the required and optional arguments the toolbox reports come from the tool itself`() {
        withWiredTools { tools ->
            val registrar = ToolRegistrar(server(), tools)

            for (tool in tools) {
                val reported = registrar.snapshot.registered.first { it.name == tool.name }
                assertEquals(
                    AppToolSchema.requiredParameters(tool.definition),
                    reported.requiredParameters,
                    tool.name + " reports required arguments the tool does not have",
                )
                assertEquals(
                    AppToolSchema.optionalParameters(tool.definition),
                    reported.optionalParameters,
                    tool.name + " reports optional arguments the tool does not have",
                )
            }
        }
    }

    /**
     * The wired list, resolved.
     *
     * The DI list is a list of `get<XTool>()` calls, so it cannot be read by a
     * parser and has to be resolved — which means the graph, and a place for the
     * database to live.
     */
    private fun withWiredTools(block: (List<AppTool>) -> Unit) {
        val home = createTempDirectory("mcp-surface-parity").toFile()
        val previousHome = System.getProperty("user.home")
        val previousName = System.getProperty("user.name")
        System.setProperty("user.home", home.absolutePath)
        if (System.getProperty("user.name").isNullOrBlank()) System.setProperty("user.name", "test")
        val app =
            koinApplication {
                modules(
                    listOf(jvmPlatformModule(File(home, "app")), coreLoggingModule()) +
                        domainModule(ProfileId.fromString("ai-agent")),
                )
            }
        try {
            block(app.koin.get())
        } finally {
            runCatching { app.close() }
            if (previousHome !=
                null
            ) {
                System.setProperty("user.home", previousHome)
            } else {
                System.clearProperty("user.home")
            }
            if (previousName !=
                null
            ) {
                System.setProperty("user.name", previousName)
            } else {
                System.clearProperty("user.name")
            }
        }
    }

    private companion object {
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
}
