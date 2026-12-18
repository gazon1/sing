package com.singularity.todo.mcp

import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.ai.filterTools
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.observability.ToolCallContext
import com.singularity.todo.core.observability.ToolCallError
import com.singularity.todo.core.observability.ToolCallRecorder
import com.singularity.todo.core.observability.ToolCallSource
import com.singularity.todo.feature.ai.McpToolCatalog
import com.singularity.todo.mcp.errors.ErrorMapper
import com.singularity.todo.mcp.errors.McpToolError
import com.singularity.todo.mcp.schema.AppToolSchema
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TaskSupport
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolExecution
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Bridges app-owned [AppTool] instances to the MCP [Server] tool registry.
 *
 * Each tool exposes:
 * - [AppTool.name] and [AppTool.description] — what the client sees;
 * - [AppTool.definition] — the JSON Schema of the arguments, derived from the same
 *   serializer that decodes them;
 * - [AppTool.execute] — the call itself, which takes the arguments as JSON and answers
 *   with text.
 *
 * Per-call pipeline: read the arguments as JSON, hand them to the tool, then forward the
 * result as both `text` content and (when parseable) `structuredContent`.
 *
 * ## The kill switch
 *
 * A tool whose remote-config flag is `false` is **never registered**: it does not appear
 * in `tools/list` and it cannot be called. That is the point — a disabled tool that is
 * still in the schema costs the agent context and invites a call that must fail.
 *
 * The in-app agent reads these flags too, and the switch is applied by the same rule in
 * both places — [com.singularity.todo.core.ai.filterTools]. Until 2026-10-20 neither
 * applied it: the tool ID the rule keys on could not be resolved, so a flag never
 * matched a tool. The rule was fixed at its owner; see ADR
 * `2026-10-20-the-kill-switch-was-never-applied`.
 *
 * The flags are **global**: the remote-config cache is a single row, so a disabled tool
 * is disabled for every profile and every consumer of that database. They are an
 * *operational* control — a way to take a broken tool out of the loop — and not a
 * safety boundary: when the configuration cannot be read, the policy is fail-open and
 * every tool is enabled. [snapshot] reports which of those two happened.
 */
class ToolRegistrar(
    private val server: Server,
    tools: List<AppTool>,
    private val toolFlags: Map<String, Boolean> = emptyMap(),
    private val configurationStatus: ConfigurationStatus = ConfigurationStatus.UNAVAILABLE,
    private val configurationFetchedAtEpochMillis: Long? = null,
    private val recorder: ToolCallRecorder? = null,
    private val sessionContext: () -> ToolCallContext = { ToolCallContext() },
) {
    /**
     * The tool list is handed in, not fetched from a global context.
     *
     * The registrar used to reach into the global Koin context itself, which made the
     * only test of the kill switch depend on global state — and a test that starts and
     * stops a global container races with every other test in the same JVM. Resolving
     * the list at the edge (the server entry point) keeps this class a pure function of
     * its arguments, which is what the test wants to assert about.
     */
    private val enabledTools: List<AppTool> = filterTools(tools, toolFlags)
    private val disabledTools: List<AppTool> = tools.filterNot { it in enabledTools }

    /**
     * What the toolbox looks like right now, and why.
     *
     * Built once, here, because this is the only place that knows both halves: the
     * catalogue says which tools are *declared*, and the filtering says which are
     * *exposed*. Everything that reports on the toolbox reads this one object.
     */
    val snapshot: ToolsetSnapshot = buildSnapshot()

    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = false
        }

    fun registerAll() {
        enabledTools.forEach { registerOne(it) }
    }

    private fun buildSnapshot(): ToolsetSnapshot {
        val registered = enabledTools.map { describe(it) }
        val disabled = disabledTools.map { describe(it) }
        // A flag that names no exposed tool did not switch anything off — and the
        // operator who set it believes it did. The names are reported, not dropped.
        val exposed = (registered + disabled).map { it.name }.toSet()
        val unmatched = toolFlags.keys.filterNot { it in exposed }.sorted()
        return ToolsetSnapshot(
            identity =
                ToolboxIdentity(
                    buildVersion = ToolboxIdentityFactory.buildVersion(),
                    checkout = ToolboxIdentityFactory.checkout(),
                    catalogFingerprint = ToolboxIdentityFactory.catalogFingerprint(),
                    activeToolsetFingerprint = ToolboxIdentityFactory.activeToolsetFingerprint(registered),
                ),
            registered = registered,
            disabled = disabled,
            configurationStatus = configurationStatus,
            configurationFetchedAtEpochMillis = configurationFetchedAtEpochMillis,
            unmatchedFlags = unmatched,
        )
    }

    private fun describe(tool: AppTool): ToolboxToolEntry {
        val entry = McpToolCatalog.byName(tool.name)
        val annotations = entry?.annotations
        return ToolboxToolEntry(
            name = tool.name,
            description = tool.description,
            domain = entry?.domain ?: "unknown",
            readOnly = annotations?.readOnlyHint ?: false,
            destructive = annotations?.destructiveHint ?: false,
            idempotent = annotations?.idempotentHint ?: false,
            requiredParameters = AppToolSchema.requiredParameters(tool.definition),
            optionalParameters = AppToolSchema.optionalParameters(tool.definition),
        )
    }

    private fun registerOne(tool: AppTool) {
        val name = tool.name
        val description = tool.description
        val inputSchema: ToolSchema = AppToolSchema.build(tool.definition)
        val annotations = McpToolCatalog.byName(name)?.annotations

        // Output schema: we pass an empty schema so the MCP client does not
        // validate structuredContent against the input schema. A tool has no separate
        // output schema, and passing inputSchema here (previous bug) caused Fred Perry's
        // client to reject responses whose JSON lacked required input fields (e.g.
        // write_adr returning {slug,path,title} but the client expected {slug,title,body}).
        val emptyOutputSchema =
            ToolSchema(
                schema = null as String?,
                properties = JsonObject(emptyMap()),
                required = emptyList(),
                defs = null as JsonObject?,
            )

        server.addTool(
            name,
            description,
            inputSchema,
            "",
            emptyOutputSchema,
            annotations?.toMcpAnnotations(),
            ToolExecution(TaskSupport.Optional),
            JsonObject(emptyMap()),
        ) { request: CallToolRequest -> handleToolCall(tool, request) }
    }

    private suspend fun handleToolCall(
        tool: AppTool,
        request: CallToolRequest,
    ): CallToolResult {
        // The measurement happens here, at the dispatch boundary, because this is the
        // only place that knows the call's arguments, its outcome and its error kind.
        val recorder = recorder
        if (recorder == null) return dispatch(tool, request)
        return recorder.timed(
            tool = tool.name,
            source = ToolCallSource.MCP,
            context = sessionContext(),
            classify = ::classifyFailure,
        ) { dispatch(tool, request) }
    }

    /**
     * The error *code* of a failure, and whether the caller can act on it.
     *
     * A code, never the message: an exception message can carry arguments, paths and
     * server responses, and a record outlives the session it describes.
     */
    private fun classifyFailure(error: Throwable): ToolCallError =
        when (error) {
            is McpToolError.Validation -> ToolCallError("validation", business = true)
            is McpToolError.NotFound -> ToolCallError("not_found", business = true)
            is McpToolError.Conflict -> ToolCallError("conflict", business = true)
            is McpToolError.Unauthorized -> ToolCallError("unauthorized", business = true)
            is McpToolError.Internal -> ToolCallError("internal", business = false)
            else -> ToolCallError("internal", business = false)
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun dispatch(
        tool: AppTool,
        request: CallToolRequest,
    ): CallToolResult {
        val arguments = request.arguments ?: JsonObject(emptyMap())

        return try {
            val resultString: String = tool.execute(arguments)

            val structuredContent =
                runCatchingCancellable {
                    json.parseToJsonElement(resultString).jsonObject
                }.getOrNull()

            CallToolResult(
                content = listOf(TextContent(text = resultString)),
                structuredContent = structuredContent,
                isError = false,
            )
        } catch (cancellation: CancellationException) {
            // A cancelled call is not a failed call: the caller cancelled it, and the
            // cancellation has to reach it.
            throw cancellation
        } catch (malformed: SerializationException) {
            // Arguments that do not fit the tool are the caller's mistake, and the caller
            // can act on being told so: the text goes back with `isError: true` and the
            // model reads it and tries again with something that fits.
            //
            // Letting it fall through to the internal tier made it a JSON-RPC error instead:
            // a protocol-level failure the caller cannot correct, over a typo in an argument.
            ErrorMapper.toResult(
                McpToolError.Validation(
                    field = tool.name,
                    text = "The arguments do not fit the tool \"${tool.name}\": ${malformed.message}",
                    cause = malformed,
                ),
            )
        } catch (e: McpToolError) {
            // Two-tier error model: business errors surface as isError=true text
            // (LLM can read & self-correct); Internal errors become JSON-RPC -32603
            // (server-side log only — never leak stack traces to the LLM).
            ErrorMapper.toResult(e)
        } catch (e: Exception) {
            // The caller's answer is a code, not the failure's text: an exception message can
            // carry arguments, paths and server responses, and this one is read by the agent.
            // The cause stays on the error, where the mapper logs it.
            ErrorMapper.toResult(McpToolError.Internal(code = "tool_call_failed", cause = e))
        }
    }
}
