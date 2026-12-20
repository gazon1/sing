package com.singularity.todo.feature.ai.tools

import co.touchlab.kermit.Logger
import com.singularity.todo.core.ai.JsonTool
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.answer
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.feature.ai.prompts.Prompts
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable

@Serializable
data class ExtractActionsInput(val title: String, val body: String)

@Serializable
data class ExtractActionsOutput(val actions: List<String>)

class ExtractActionsTool(private val completionPort: CompletionPort, private val models: ModelResolver) :
    JsonTool<ExtractActionsInput>(ExtractActionsInput.serializer(), NAME, DESCRIPTION) {
    private val logger = Logger.withTag("ExtractActions")

    override suspend fun execute(args: ExtractActionsInput): String {
        val text =
            completionPort.answer(
                systemPrompt = Prompts.extractActionsSystem,
                userPrompt = Prompts.extractActionsUser(args.title, args.body),
                models = models,
            )
        return try {
            kotlinx.serialization.json.Json.decodeFromString<ExtractActionsOutput>(text).let { out ->
                kotlinx.serialization.json.Json
                    .encodeToString(ExtractActionsOutput.serializer(), out)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(e) { "failed" }
            val actions =
                runCatchingCancellable {
                    kotlinx.serialization.json.Json.decodeFromString<List<String>>(
                        text,
                    )
                }.getOrNull() ?: emptyList()
            kotlinx.serialization.json.Json.encodeToString(
                ExtractActionsOutput.serializer(),
                ExtractActionsOutput(actions),
            )
        }
    }

    companion object {
        const val NAME = "extract_actions"
        const val DESCRIPTION = "Extract actionable tasks from a note."
    }
}
