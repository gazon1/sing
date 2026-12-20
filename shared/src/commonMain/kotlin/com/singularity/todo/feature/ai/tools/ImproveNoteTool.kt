package com.singularity.todo.feature.ai.tools

import co.touchlab.kermit.Logger
import com.singularity.todo.core.ai.JsonTool
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.answer
import com.singularity.todo.core.llm.contract.CompletionPort
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable

@Serializable
data class ImproveNoteInput(val title: String, val body: String)

@Serializable
data class ImproveNoteOutput(val title: String, val body: String)

class ImproveNoteTool(private val completionPort: CompletionPort, private val models: ModelResolver) :
    JsonTool<ImproveNoteInput>(ImproveNoteInput.serializer(), NAME, DESCRIPTION),
    TypedTool<ImproveNoteInput, ImproveNoteOutput> {
    private val logger = Logger.withTag("ImproveNote")

    /** The persona both paths ask with — the two paths differ only in what they answer with. */
    private val systemPrompt =
        "You are an expert writing assistant. Improve the following note for clarity, " +
            "conciseness, and readability. Return a JSON object with 'title' (improved title, " +
            "max 80 chars) and 'body' (improved content, markdown supported). Preserve the " +
            "original intent."

    /**
     * Agent path: returns JSON string (used by the model executor + encodeResultToString).
     * The double-encode is intentional — the agent needs a JSON string, not a deserialized object.
     */
    override suspend fun execute(args: ImproveNoteInput): String {
        val text =
            completionPort.answer(
                systemPrompt = systemPrompt,
                userPrompt = "Title: ${args.title}\n\nBody:\n${args.body}",
                models = models,
            )
        return try {
            kotlinx.serialization.json.Json.decodeFromString<ImproveNoteOutput>(text).let { out ->
                kotlinx.serialization.json.Json
                    .encodeToString(ImproveNoteOutput.serializer(), out)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(e) { "failed" }
            // Fallback: return original if parsing fails
            kotlinx.serialization.json.Json.encodeToString(
                ImproveNoteOutput.serializer(),
                ImproveNoteOutput(args.title, args.body),
            )
        }
    }

    /**
     * Use-case path: returns the deserialized domain object directly.
     * Eliminates the JSON → String → JSON round-trip of the agent path.
     */
    override suspend fun executeTyped(args: ImproveNoteInput): ImproveNoteOutput {
        val text =
            completionPort.answer(
                systemPrompt = systemPrompt,
                userPrompt = "Title: ${args.title}\n\nBody:\n${args.body}",
                models = models,
            )
        return try {
            kotlinx.serialization.json.Json
                .decodeFromString<ImproveNoteOutput>(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(e) { "failed" }
            ImproveNoteOutput(args.title, args.body)
        }
    }

    companion object {
        const val NAME = "improve_note"
        const val DESCRIPTION = "Improve note clarity, conciseness, and readability."
    }
}
