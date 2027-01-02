package com.singularity.todo.core.adk.graph

import co.touchlab.kermit.Logger
import com.singularity.todo.feature.ai.decomposition.TaskDecompositionRequest
import com.singularity.todo.feature.ai.tools.DecomposeTaskOutput
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * The JSON the request and the model's answer travel in.
 *
 * One instance for both directions: the request the run is started with and the plan the model
 * answered with are read and written the same way, and a key the model adds to its answer does
 * not make the answer unreadable.
 */
private val json = Json { ignoreUnknownKeys = true }

/** The tag the reading of the model's answer is logged under. */
private const val TAG = "DecompositionPlan"

/**
 * What the plan step found.
 *
 * The plan holds the request it answers and the sub-tasks it names. It is the app's own type,
 * so the edge between the two steps is checked on both sides.
 */
@Serializable
internal data class DecompositionPlan(
    /** The request the plan answers. */
    val request: TaskDecompositionRequest,
    /** The sub-tasks the plan names. Empty when it names none. */
    val titles: List<String>,
    /** How many sub-tasks the plan named beyond the cap. */
    val dropped: Int,
)

/**
 * The request, as the text the run is started with.
 *
 * The request crosses into the graph as JSON in the run's message: it is the one format the
 * runtime's own entry point takes, and one format is enough.
 */
internal fun TaskDecompositionRequest.toRunMessage(): String =
    json.encodeToString(TaskDecompositionRequest.serializer(), this)

/**
 * The request the run was started with.
 *
 * @throws SerializationException when the message is not a request -- a run that was started
 *   with something else is a run that fails, not a run that guesses.
 */
internal fun requestFromMessage(text: String): TaskDecompositionRequest =
    json.decodeFromString(TaskDecompositionRequest.serializer(), text)

/**
 * The sub-tasks the model named.
 *
 * The answer is a JSON object with a `subTasks` array; a model that answered in plain text is
 * read line by line, which is what the tool has always done. Only a failure of the reading is
 * caught -- a `SerializationException`, and nothing else: a malformed answer is answered by the
 * other reading and the reason for it is written to the log, while a failure of the JVM is a
 * failure of the run.
 *
 * What the answer holds is read the same way every time; the log is the only thing that differs
 * between two readings of the same answer.
 */
internal fun parseTitles(text: String): List<String> =
    try {
        json.decodeFromString(DecomposeTaskOutput.serializer(), text).subTasks.mapNotNull { normalizeTitle(it) }
    } catch (malformed: SerializationException) {
        // The answer is not JSON: the model answered in plain text, which the format allows,
        // and the answer is read line by line. The failure of the JSON reading is not lost --
        // it says which of the two readings was taken and why.
        Logger.withTag(TAG).d(malformed) { "the model's answer is not JSON: it is read line by line" }
        plainTextTitles(text)
    }

/**
 * The titles a plain-text answer names: one per line.
 *
 * The brackets of a JSON answer are not titles: a model that answered with an array of strings
 * is read as what it is -- punctuation and titles -- and the punctuation is dropped.
 */
private fun plainTextTitles(text: String): List<String> =
    text
        .lines()
        .filterNot { it.trimStart().startsWith("[") || it.trimStart().startsWith("]") }
        .mapNotNull { normalizeTitle(it) }

/**
 * A title the user can read, or null when the model named nothing.
 *
 * A list of sub-tasks is read as the titles it names, and a title that holds nothing but
 * punctuation and spaces is no title at all.
 */
internal fun normalizeTitle(raw: String): String? {
    val title =
        raw
            .trim()
            .removePrefix("- ")
            .removePrefix("* ")
            .trim()
            .removeSurrounding("\"")
            .trim()
    return title.ifEmpty { null }
}

/**
 * The plan of the request: the titles the model named, cut at the cap.
 *
 * The titles beyond the cap are dropped, and how many were dropped is reported with the plan.
 */
internal fun buildPlan(
    request: TaskDecompositionRequest,
    titles: List<String>,
    cap: Int,
): DecompositionPlan {
    val kept = titles.take(cap)
    return DecompositionPlan(
        request = request,
        titles = kept,
        dropped = (titles.size - kept.size).coerceAtLeast(0),
    )
}

/** The route the branch that found something takes. */
internal const val ROUTE_FOUND = "found"

/** The route the branch that found nothing takes. It selects the default edge. */
internal const val ROUTE_EMPTY = "empty"

/**
 * The route a plan takes: the branch that proposes, or the branch that does not.
 *
 * A plan that names no sub-task has nothing to propose, and the branch that says so is the one
 * the run takes.
 */
internal fun routeFor(titles: List<String>): String = if (titles.isEmpty()) ROUTE_EMPTY else ROUTE_FOUND
