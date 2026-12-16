package com.singularity.todo.desktopai

import ai.koog.agents.core.tools.SimpleTool
import ai.koog.agents.core.tools.Tool
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.serialization.JSONObject
import ai.koog.serialization.kotlinx.KotlinxSerializer
import com.singularity.todo.core.ai.filterTools
import com.singularity.todo.feature.ai.McpToolCatalog
import com.singularity.todo.feature.ai.WriteBehavior
import com.singularity.todo.mcp.schema.KoogJsonSchemaBuilder
import com.singularity.todo.mcp.schema.toKoog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.springframework.ai.agent.AttributeKey
import org.springframework.ai.agent.ExecutionContext
import org.springframework.ai.chat.model.ToolContext
import org.springframework.ai.tool.ToolCallback
import org.springframework.ai.tool.definition.DefaultToolDefinition
import org.springframework.ai.tool.metadata.DefaultToolMetadata

/**
 * The write permit, carried on the run's [ExecutionContext].
 *
 * The value is the comma-separated list of tools a human approved **for this run**.
 * A permit is only ever written from a decision a human made, never from the model's
 * own output, so a model that asks for a write twice does not get two permits.
 */
val WRITE_PERMIT: AttributeKey<String> = AttributeKey.of("singularity.write-permit", String::class.java)

/**
 * The key a permit travels under when there is no run to hang it on.
 *
 * The graph API hands the callback the run's [ExecutionContext], and the permit is an
 * attribute of it. Spring AI's stable [org.springframework.ai.chat.client.ChatClient]
 * has no such context, but it does have a tool context — so the permit travels there
 * instead. One rule, two carriers.
 */
const val PERMIT_KEY: String = "singularity.write-permit"

/**
 * A write was attempted without a human permit naming that tool.
 *
 * It is thrown rather than returned as text: a refusal that reads like an answer is a
 * refusal the model can talk its way past, and the point of the permit is that the
 * write does not happen.
 */
class WriteNotApprovedException(val toolName: String) :
    RuntimeException("The tool " + toolName + " writes to the user's data and no human approved it.")

/**
 * The application's canonical tools, wearing Spring AI's [ToolCallback] interface.
 *
 * ## What the spike owns and what it does not
 *
 * The spike owns **the adaptation**: how a Koog [Tool] looks to a Spring model. It does
 * not own the tools, their names, their schemas, their write behaviour or their kill
 * switch — those are the application's, and they are read from the application's own
 * owners:
 *
 *  - the *declared surface* comes from [McpToolCatalog]; a tool the catalogue does not
 *    know is not exposed at all, because the catalogue is what the application says it
 *    offers;
 *  - the *input schema* comes from [KoogJsonSchemaBuilder], the application's own
 *    Koog-descriptor-to-JSON-Schema translation, so the model sees the same schema the
 *    MCP server publishes;
 *  - the *kill switch* comes from [filterTools], the same function the MCP server and
 *    the in-app agent use, so a tool disabled in remote config is disabled here too.
 *
 * ## The write rule
 *
 * A tool the catalogue marks [WriteBehavior.PROPOSAL_WRITE] changes the user's data
 * only after a human confirmed a proposal. The bridge enforces that at the last
 * possible moment — inside the callback, where the permit is checked — so a graph that
 * forgets to ask cannot write anyway. The permit names the approved tools, so an
 * approval of one tool is not an approval of another.
 *
 * [WriteBehavior.DIRECT_WRITE_EXCEPTION] tools are the application's own declared
 * exceptions (they write decision files, not user data) and keep the app's rule: they
 * do not need a permit.
 */
class SpringToolBridge(
    tools: List<Tool<*, *>>,
    toolFlags: Map<String, Boolean> = emptyMap(),
    /**
     * Whether Spring is told that a write needs a confirmation of its own.
     *
     * The default is `false`, and the reason is measured, not stylistic: Spring AI
     * 2.1 reads this flag in its tool-calling manager, and a tool that carries it is
     * simply never executed by `ChatClient` — the call comes back with no text and
     * no error, and the write does not happen. The stable API's own release channel
     * for that flag (`ToolCallConfirmationPolicy`, `ToolCallDecisions`) is reachable
     * only through a hand-built `ToolCallingManager`, not through the client this
     * spike uses.
     *
     * So the app's permit — checked inside the callback, where the write would
     * happen — is the only gate that is actually a gate. The flag is switched on in
     * one test, to record what the platform does with it.
     */
    private val springConfirmation: Boolean = false,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = false
        }

    private val serializer = KotlinxSerializer(json)

    /** The tools the kill switch left on. */
    private val enabledTools: List<Tool<*, *>> = filterTools(tools, toolFlags)

    /** The tools that are on but that the catalogue does not declare. */
    val undeclaredTools: List<String> =
        enabledTools
            .filter { McpToolCatalog.byName(it.descriptor.name) == null }
            .map { it.descriptor.name }

    private val exposedTools: List<Tool<*, *>> =
        enabledTools.filter { McpToolCatalog.byName(it.descriptor.name) != null }

    /** The tools the kill switch turned off. */
    val disabledTools: List<String> =
        tools.filterNot { it in enabledTools }.map { it.descriptor.name }

    /** The names of the tools the model may call. */
    val exposedToolNames: List<String> = exposedTools.map { it.descriptor.name }

    /**
     * How a tool writes, according to the application's catalogue.
     *
     * A name the catalogue does not know is treated as [WriteBehavior.PROPOSAL_WRITE] —
     * the strictest answer — because "I do not know what this does" is not a reason to
     * let it write.
     */
    fun writeBehaviorOf(toolName: String): WriteBehavior =
        McpToolCatalog.byName(toolName)?.writeBehavior ?: WriteBehavior.PROPOSAL_WRITE

    /** Whether a tool needs a human permit before it may run. */
    fun needsPermit(toolName: String): Boolean = writeBehaviorOf(toolName) == WriteBehavior.PROPOSAL_WRITE

    /** The Spring callbacks for the exposed tools. */
    fun callbacks(): List<ToolCallback> = exposedTools.map { adapt(it) }

    private fun adapt(tool: Tool<*, *>): ToolCallback {
        val descriptor = tool.descriptor
        val behavior = writeBehaviorOf(descriptor.name)
        return object : ToolCallback {
            override fun getToolDefinition() =
                DefaultToolDefinition
                    .builder()
                    .name(descriptor.name)
                    .description(descriptor.description)
                    .inputSchema(inputSchema(descriptor))
                    .build()

            override fun getToolMetadata() =
                DefaultToolMetadata
                    .builder()
                    .requiresConfirmation(
                        springConfirmation && behavior == WriteBehavior.PROPOSAL_WRITE,
                    ).build()

            override fun call(input: String): String = call(input, ToolContext(emptyMap()))

            override fun call(
                input: String,
                toolContext: ToolContext?,
            ): String {
                if (behavior == WriteBehavior.PROPOSAL_WRITE && !isPermitted(toolContext, descriptor.name)) {
                    throw WriteNotApprovedException(descriptor.name)
                }
                return execute(tool, input)
            }
        }
    }

    /**
     * Whether the run carries a permit naming [toolName].
     *
     * The permit is read from the run's [ExecutionContext], which Spring hands to the
     * callback through the [ToolContext]. A callback invoked outside a run has no
     * context and therefore no permit.
     */
    private fun isPermitted(
        toolContext: ToolContext?,
        toolName: String,
    ): Boolean {
        val context = toolContext?.getContext().orEmpty()
        val permit =
            (context[ExecutionContext.KEY] as? ExecutionContext)?.getAttribute(WRITE_PERMIT)
                ?: (context[PERMIT_KEY] as? String)
                ?: return false
        return permit.split(',').any { it.trim() == toolName }
    }

    /**
     * The tool's input schema as Spring wants it: a JSON Schema document, as text.
     *
     * The translation itself is the application's ([KoogJsonSchemaBuilder]); this only
     * puts the result into the shape Spring's tool definition expects, which is the JSON
     * Schema object with `type`, `properties` and `required`.
     */
    private fun inputSchema(descriptor: ToolDescriptor): String {
        val mcpSchema = KoogJsonSchemaBuilder.build(descriptor)
        val schema =
            buildJsonObject {
                put("type", JsonPrimitive("object"))
                put("properties", mcpSchema.properties ?: JsonObject(emptyMap()))
                mcpSchema.required?.takeIf { it.isNotEmpty() }?.let { required ->
                    put("required", JsonArray(required.map { JsonPrimitive(it) }))
                }
            }
        return schema.toString()
    }

    // Spring's tool callback is synchronous, so the suspend tool is awaited on the
    // calling thread -- which is also what lets an interrupt reach the tool.
    @Suppress("UNCHECKED_CAST", "NoRunBlocking")
    private fun execute(
        tool: Tool<*, *>,
        input: String,
    ): String {
        val koogTool = tool as SimpleTool<Any>
        val args: Any =
            try {
                koogTool.decodeArgs(toKoogArguments(input), serializer)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (malformed: IllegalArgumentException) {
                return "The arguments do not fit the tool " + tool.descriptor.name + ": " + malformed.message
            }

        return try {
            runBlocking { koogTool.execute(args) }
        } catch (interrupted: InterruptedException) {
            // The run was cancelled while the tool was working. A cancelled call is not
            // a failed call, and the cancellation has to reach the caller.
            Thread.currentThread().interrupt()
            throw CancellationException("The tool " + tool.descriptor.name + " was cancelled.")
        }
    }

    /** The model's arguments (a JSON document) as the Koog tree the tools decode. */
    private fun toKoogArguments(input: String): JSONObject {
        val element: JsonElement = json.parseToJsonElement(input.ifBlank { "{}" })
        val obj = element as? JsonObject ?: JsonObject(emptyMap())
        return JSONObject(obj.mapValues { (_, value) -> value.toKoog() })
    }
}
