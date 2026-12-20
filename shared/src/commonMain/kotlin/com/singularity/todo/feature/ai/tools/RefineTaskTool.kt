package com.singularity.todo.feature.ai.tools

import com.singularity.todo.core.ai.JsonTool
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.answer
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.feature.ai.prompts.Prompts
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class RefineTaskInput(val currentTitle: String, val description: String? = null)

@Serializable
data class RefineTaskOutput(val newTitle: String)

class RefineTaskTool(private val completionPort: CompletionPort, private val models: ModelResolver) :
    JsonTool<RefineTaskInput>(RefineTaskInput.serializer(), NAME, DESCRIPTION) {
    override suspend fun execute(args: RefineTaskInput): String {
        val text =
            completionPort.answer(
                systemPrompt = Prompts.refineSystem,
                userPrompt = Prompts.refineUser(args.currentTitle, args.description),
                models = models,
            )
        return Json.encodeToString(RefineTaskOutput.serializer(), RefineTaskOutput(text.trim()))
    }

    companion object {
        const val NAME = "refine_task"
        const val DESCRIPTION = "Rewrite the task title to be clearer and more actionable."
    }
}
