package com.singularity.todo.core.ai

import com.singularity.todo.core.llm.contract.ToolDefinition
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * A tool the model may call, in application-owned terms.
 *
 * This is the whole contract the model, the tool loop and the MCP server see:
 * a name, a description, the JSON Schema of its arguments, and a call that takes
 * the arguments as JSON and answers with text. No framework type appears in it.
 */
interface AppTool {
    /** The name the model calls the tool by — snake_case, as the catalogue declares it. */
    val name: String

    /** The description the model reads before calling the tool. */
    val description: String

    /** The tool as the model request sees it: name, description and argument schema. */
    val definition: ToolDefinition

    /**
     * Runs the tool with the arguments the model sent.
     *
     * The arguments arrive as JSON and are decoded by the tool's own serializer;
     * arguments that do not fit raise [kotlinx.serialization.SerializationException].
     */
    suspend fun execute(arguments: JsonElement): String
}

/**
 * The JSON the tools' arguments are read with.
 *
 * Unknown fields are ignored: a model that sends an extra field it invented must
 * not lose the call over it.
 */
val ToolJson: Json = Json { ignoreUnknownKeys = true }

/**
 * A tool whose arguments are one typed value, decoded from the model's JSON.
 *
 * The typed [execute] is what the tool's own code is written against; the JSON
 * [execute] is what the model, the loop and the MCP server call. The schema of the
 * arguments is derived from the same serializer that decodes them, so the schema
 * the model reads and the arguments the tool accepts cannot drift apart.
 */
abstract class JsonTool<I : Any>(
    private val serializer: KSerializer<I>,
    final override val name: String,
    final override val description: String,
) : AppTool {
    override val definition: ToolDefinition by lazy {
        ToolDefinition(
            name = name,
            description = description,
            parametersJsonSchema = JsonSchema.of(serializer),
        )
    }

    override suspend fun execute(arguments: JsonElement): String =
        execute(ToolJson.decodeFromJsonElement(serializer, arguments))

    /** Runs the tool with the arguments already decoded. */
    abstract suspend fun execute(args: I): String
}
