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
data class SuggestTagsInput(val title: String, val body: String)

@Serializable
data class SuggestTagsOutput(val tags: List<String>)

class SuggestTagsTool(private val completionPort: CompletionPort, private val models: ModelResolver) :
    JsonTool<SuggestTagsInput>(SuggestTagsInput.serializer(), NAME, DESCRIPTION) {
    private val logger = Logger.withTag("SuggestTags")

    override suspend fun execute(args: SuggestTagsInput): String {
        val text =
            completionPort.answer(
                systemPrompt = Prompts.suggestTagsSystem,
                userPrompt = Prompts.suggestTagsUser(args.title, args.body),
                models = models,
            )
        return try {
            kotlinx.serialization.json.Json.decodeFromString<SuggestTagsOutput>(text).let { out ->
                kotlinx.serialization.json.Json
                    .encodeToString(SuggestTagsOutput.serializer(), out)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(e) { "failed" }
            val tags =
                runCatchingCancellable {
                    kotlinx.serialization.json.Json.decodeFromString<List<String>>(
                        text,
                    )
                }.getOrNull() ?: emptyList()
            kotlinx.serialization.json.Json.encodeToString(
                SuggestTagsOutput.serializer(),
                SuggestTagsOutput(tags),
            )
        }
    }

    companion object {
        const val NAME = "suggest_tags"
        const val DESCRIPTION = "Suggest tags for a note."
    }
}
