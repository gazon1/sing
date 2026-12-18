package com.singularity.todo.feature.ai.tools

import co.touchlab.kermit.Logger
import com.singularity.todo.core.ai.JsonTool
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.answer
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.feature.ai.prompts.Prompts
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class GenerateChecklistInput(val title: String, val description: String? = null)

@Serializable
data class GenerateChecklistOutput(val steps: List<String>)

class GenerateChecklistTool(private val completionPort: CompletionPort, private val models: ModelResolver) :
    JsonTool<GenerateChecklistInput>(GenerateChecklistInput.serializer(), NAME, DESCRIPTION) {
    private val logger = Logger.withTag("GenerateChecklist")

    override suspend fun execute(args: GenerateChecklistInput): String {
        val text =
            completionPort.answer(
                systemPrompt = Prompts.generateChecklistSystem,
                userPrompt = Prompts.generateChecklistUser(args.title, args.description),
                models = models,
            )
        return try {
            val steps = Json.decodeFromString<GenerateChecklistOutput>(text).steps
            Json.encodeToString(GenerateChecklistOutput.serializer(), GenerateChecklistOutput(steps))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(e) { "failed" }
            val lines =
                text
                    .lines()
                    .filter { it.isNotBlank() && !it.startsWith("[") && !it.startsWith("]") }
                    .map {
                        it
                            .trim()
                            .removePrefix("- ")
                            .removePrefix("* ")
                            .removeSurrounding("\"")
                    }
            Json.encodeToString(GenerateChecklistOutput.serializer(), GenerateChecklistOutput(lines))
        }
    }

    companion object {
        const val NAME = "generate_checklist"
        const val DESCRIPTION = "Generate a checklist of steps to complete a task."
    }
}
