package com.singularity.todo.feature.ai.tools

import com.singularity.todo.core.ai.JsonTool
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.answer
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.feature.ai.prompts.Prompts
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class PickTimeInput(val title: String, val description: String? = null)

@Serializable
data class PickTimeOutput(val suggestedTime: String)

class PickTimeTool(private val completionPort: CompletionPort, private val models: ModelResolver) :
    JsonTool<PickTimeInput>(PickTimeInput.serializer(), NAME, DESCRIPTION) {
    override suspend fun execute(args: PickTimeInput): String {
        val text =
            completionPort.answer(
                systemPrompt = Prompts.pickTimeSystem,
                userPrompt = Prompts.pickTimeUser(args.title, args.description),
                models = models,
            )
        return Json.encodeToString(PickTimeOutput.serializer(), PickTimeOutput(text.trim()))
    }

    companion object {
        const val NAME = "pick_time"
        const val DESCRIPTION = "Suggest the best time slot for today or tomorrow for a task."
    }
}
