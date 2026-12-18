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
import kotlinx.serialization.json.Json

@Serializable
data class DecomposeTaskInput(val title: String, val description: String? = null)

@Serializable
data class DecomposeTaskOutput(val subTasks: List<String>)

class DecomposeTaskTool(private val completionPort: CompletionPort, private val models: ModelResolver) :
    JsonTool<DecomposeTaskInput>(DecomposeTaskInput.serializer(), NAME, DESCRIPTION) {
    private val logger = Logger.withTag("DecomposeTask")

    override suspend fun execute(args: DecomposeTaskInput): String {
        val text =
            completionPort.answer(
                systemPrompt = Prompts.decomposeTaskSystem,
                userPrompt = Prompts.decomposeTaskUser(args.title, args.description),
                models = models,
            )
        return try {
            val items = Json.decodeFromString<DecomposeTaskOutput>(text).subTasks
            Json.encodeToString(DecomposeTaskOutput.serializer(), DecomposeTaskOutput(items))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(e) { "failed" }
            val items = runCatchingCancellable { Json.decodeFromString<List<String>>(text) }.getOrNull() ?: emptyList()
            Json.encodeToString(DecomposeTaskOutput.serializer(), DecomposeTaskOutput(items))
        }
    }

    companion object {
        const val NAME = "decompose_task"
        const val DESCRIPTION = "Break a task into smaller, actionable sub-tasks."
    }
}
