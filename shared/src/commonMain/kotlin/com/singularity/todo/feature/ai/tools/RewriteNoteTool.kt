package com.singularity.todo.feature.ai.tools

import co.touchlab.kermit.Logger
import com.singularity.todo.core.ai.JsonTool
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.answer
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.feature.ai.prompts.Prompts
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable

enum class RewriteTone {
    OneLiner,
    Tldr,
    Structured,
}

@Serializable
data class RewriteNoteInput(val title: String, val body: String, val tone: String = "OneLiner")

@Serializable
data class RewriteNoteOutput(val title: String, val body: String)

class RewriteNoteTool(private val completionPort: CompletionPort, private val models: ModelResolver) :
    JsonTool<RewriteNoteInput>(RewriteNoteInput.serializer(), NAME, DESCRIPTION),
    TypedTool<RewriteNoteInput, RewriteNoteOutput> {
    private val logger = Logger.withTag("RewriteNote")

    /**
     * Agent path: returns JSON string (used by the model executor + encodeResultToString).
     * The double-encode is intentional — the agent needs a JSON string, not a deserialized object.
     */
    override suspend fun execute(args: RewriteNoteInput): String {
        val toneLabel = args.tone
        val systemPrompt =
            when (args.tone) {
                "Tldr" -> {
                    """
                    You are an expert writing assistant. Rewrite the following note as a concise TLDR —
                    a short, punchy summary with the most important takeaways. Return a JSON object
                    with 'title' and 'body' fields.
                    """.trimIndent()
                }

                "Structured" -> {
                    """
                    You are an expert writing assistant. Rewrite the following note with clear structure —
                    headings, bullet points, and sections. Return a JSON object with 'title' and 'body' fields.
                    """.trimIndent()
                }

                else -> {
                    Prompts.rewriteNoteSystem + " Style: one concise paragraph."
                }
            }
        val text =
            completionPort.answer(
                systemPrompt = systemPrompt,
                userPrompt = Prompts.rewriteNoteUser(args.title, args.body, toneLabel),
                models = models,
            )
        return try {
            kotlinx.serialization.json.Json.decodeFromString<RewriteNoteOutput>(text).let { out ->
                kotlinx.serialization.json.Json
                    .encodeToString(RewriteNoteOutput.serializer(), out)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(e) { "failed" }
            kotlinx.serialization.json.Json.encodeToString(
                RewriteNoteOutput.serializer(),
                RewriteNoteOutput(args.title, args.body),
            )
        }
    }

    /**
     * Use-case path: returns the deserialized domain object directly.
     * Eliminates the JSON → String → JSON round-trip of the agent path.
     */
    override suspend fun executeTyped(args: RewriteNoteInput): RewriteNoteOutput {
        val toneLabel = args.tone
        val systemPrompt =
            when (args.tone) {
                "Tldr" -> {
                    """
                    You are an expert writing assistant. Rewrite the following note as a concise TLDR —
                    a short, punchy summary with the most important takeaways. Return a JSON object
                    with 'title' and 'body' fields.
                    """.trimIndent()
                }

                "Structured" -> {
                    """
                    You are an expert writing assistant. Rewrite the following note with clear structure —
                    headings, bullet points, and sections. Return a JSON object with 'title' and 'body' fields.
                    """.trimIndent()
                }

                else -> {
                    Prompts.rewriteNoteSystem + " Style: one concise paragraph."
                }
            }
        val text =
            completionPort.answer(
                systemPrompt = systemPrompt,
                userPrompt = Prompts.rewriteNoteUser(args.title, args.body, toneLabel),
                models = models,
            )
        return try {
            kotlinx.serialization.json.Json
                .decodeFromString<RewriteNoteOutput>(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(e) { "failed" }
            RewriteNoteOutput(args.title, args.body)
        }
    }

    companion object {
        const val NAME = "rewrite_note"
        const val DESCRIPTION = "Rewrite a note in a different style (OneLiner, TLDR, or Structured)."
    }
}
