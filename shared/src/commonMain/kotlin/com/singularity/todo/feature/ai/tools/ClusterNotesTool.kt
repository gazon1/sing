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
data class ClusterNotesInput(val notes: List<String>)

@Serializable
data class ClusterNotesOutput(val clusters: Map<String, List<String>>)

class ClusterNotesTool(private val completionPort: CompletionPort, private val models: ModelResolver) :
    JsonTool<ClusterNotesInput>(ClusterNotesInput.serializer(), NAME, DESCRIPTION) {
    private val logger = Logger.withTag("ClusterNotes")

    override suspend fun execute(args: ClusterNotesInput): String {
        val text =
            completionPort.answer(
                systemPrompt = Prompts.clusterNotesSystem,
                userPrompt = Prompts.clusterNotesUser(args.notes),
                models = models,
            )
        return try {
            Json.decodeFromString<ClusterNotesOutput>(text).let { out ->
                Json.encodeToString(ClusterNotesOutput.serializer(), out)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(e) { "failed" }
            "{}"
        }
    }

    companion object {
        const val NAME = "cluster_notes"
        const val DESCRIPTION = "Group note titles into thematic clusters."
    }
}
