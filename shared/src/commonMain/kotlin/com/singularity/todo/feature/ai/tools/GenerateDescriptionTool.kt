package com.singularity.todo.feature.ai.tools

import com.singularity.todo.core.ai.JsonTool
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.answer
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.feature.ai.prompts.Prompts
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class GenerateDescriptionInput(val title: String)

@Serializable
data class GenerateDescriptionOutput(val description: String)

class GenerateDescriptionTool(private val completionPort: CompletionPort, private val models: ModelResolver) :
    JsonTool<GenerateDescriptionInput>(GenerateDescriptionInput.serializer(), NAME, DESCRIPTION) {
    override suspend fun execute(args: GenerateDescriptionInput): String {
        val text =
            completionPort.answer(
                systemPrompt = Prompts.generateDescriptionSystem,
                userPrompt = Prompts.generateDescriptionUser(args.title),
                models = models,
            )
        return Json.encodeToString(GenerateDescriptionOutput.serializer(), GenerateDescriptionOutput(text.trim()))
    }

    companion object {
        const val NAME = "generate_description"
        const val DESCRIPTION = "Generate a brief description for a task title."
    }
}
