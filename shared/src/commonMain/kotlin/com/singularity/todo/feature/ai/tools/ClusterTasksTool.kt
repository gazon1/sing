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
data class ClusterTasksInput(val tasks: List<String>)

@Serializable
data class ClusterTasksOutput(val clusters: Map<String, List<String>>)

class ClusterTasksTool(private val completionPort: CompletionPort, private val models: ModelResolver) :
    JsonTool<ClusterTasksInput>(ClusterTasksInput.serializer(), NAME, DESCRIPTION) {
    private val logger = Logger.withTag("ClusterTasks")

    override suspend fun execute(args: ClusterTasksInput): String {
        val text =
            completionPort.answer(
                systemPrompt = Prompts.clusterTasksSystem,
                userPrompt = Prompts.clusterTasksUser(args.tasks),
                models = models,
            )
        return try {
            Json.decodeFromString<ClusterTasksOutput>(text).let { out ->
                Json.encodeToString(ClusterTasksOutput.serializer(), out)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(e) { "failed" }
            "{}"
        }
    }

    companion object {
        const val NAME = "cluster_tasks"
        const val DESCRIPTION = "Group task titles into thematic clusters."
    }
}
