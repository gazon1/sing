package com.singularity.todo.feature.ai.tools

import com.singularity.todo.core.ai.JsonTool
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.answer
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.feature.ai.prompts.Prompts
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class SmartRewriteInput(val rawIdea: String)

@Serializable
data class SmartRewriteOutput(val newTitle: String)

class SmartRewriteTool(private val completionPort: CompletionPort, private val models: ModelResolver) :
    JsonTool<SmartRewriteInput>(SmartRewriteInput.serializer(), NAME, DESCRIPTION) {
    override suspend fun execute(args: SmartRewriteInput): String {
        val text =
            completionPort.answer(
                systemPrompt = Prompts.smartRewriteSystem,
                userPrompt = Prompts.smartRewriteUser(args.rawIdea),
                models = models,
            )
        return Json.encodeToString(SmartRewriteOutput.serializer(), SmartRewriteOutput(text.trim()))
    }

    companion object {
        const val NAME = "smart_rewrite"
        const val DESCRIPTION = "Craft a concise, actionable task title from a raw idea."
    }
}
