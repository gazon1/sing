package com.singularity.todo.feature.ai.tools

import co.touchlab.kermit.Logger
import com.singularity.todo.core.ai.JsonTool
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.answer
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.feature.ai.prompts.Prompts
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable

@Serializable
data class SummarizeNoteInput(val title: String, val body: String)

@Serializable
data class SummarizeNoteOutput(val summary: String)

class SummarizeNoteTool(private val completionPort: CompletionPort, private val models: ModelResolver) :
    JsonTool<SummarizeNoteInput>(SummarizeNoteInput.serializer(), NAME, DESCRIPTION) {
    private val logger = Logger.withTag("SummarizeNote")

    override suspend fun execute(args: SummarizeNoteInput): String {
        val text =
            completionPort.answer(
                systemPrompt = Prompts.summarizeNoteSystem,
                userPrompt = Prompts.summarizeNoteUser(args.title, args.body),
                models = models,
            )
        return try {
            kotlinx.serialization.json.Json.decodeFromString<SummarizeNoteOutput>(text).let { out ->
                kotlinx.serialization.json.Json
                    .encodeToString(SummarizeNoteOutput.serializer(), out)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(e) { "failed" }
            kotlinx.serialization.json.Json.encodeToString(
                SummarizeNoteOutput.serializer(),
                SummarizeNoteOutput("Summary unavailable."),
            )
        }
    }

    companion object {
        const val NAME = "summarize_note"
        const val DESCRIPTION = "Summarize a note in one sentence."
    }
}
