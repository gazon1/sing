package com.singularity.todo.desktopai

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A tool call the model asked for.
 *
 * The spike carries the calls between the graph's nodes as this value rather than as
 * Spring's own [org.springframework.ai.chat.messages.AssistantMessage.ToolCall]: the
 * graph's values are checkpointed, and a checkpoint has to survive a restart. A small
 * serializable value survives that; a framework type would have to be trusted to.
 */
@Serializable
data class PlannedCall(val id: String, val name: String, val arguments: String)

/** What the model answered, and what it asked for. */
@Serializable
data class Plan(val text: String = "", val calls: List<PlannedCall> = emptyList())

/**
 * The question a human is asked before a write happens.
 *
 * [calls] travels with the question on purpose: the graph's state is a single value,
 * so after the interruption the run continues with the human's answer and nothing
 * else. Carrying the calls in the question is what lets the answer say which calls it
 * approves.
 *
 * [plannedCalls] is the plan the question was built from - the read-only calls
 * included. A plan that mixes reads and writes keeps both: the human is asked about
 * the writes, and the resumed run still knows about the reads it was going to make.
 * Without it the reads would be lost at the interruption, and a run that was told to
 * read *and* to write would silently do less than it was asked.
 */
@Serializable
data class ApprovalRequest(
    val question: String,
    val calls: List<PlannedCall> = emptyList(),
    val plannedCalls: List<PlannedCall> = emptyList(),
)

/**
 * The human's answer.
 *
 * [calls] is the plan the run may execute: the whole plan when the human said yes,
 * and the part of it that needs no permit when the human said no. Which part of the
 * plan writes is not decided here - the application decides that, from its own
 * catalogue.
 */
@Serializable
data class ApprovalDecision(val approved: Boolean, val calls: List<PlannedCall> = emptyList())

/**
 * The application side of the approval.
 *
 * It is the only place that turns a question into an answer, and it only ever
 * echoes back the plan the question was built from — a decision cannot widen the set
 * of writes a run is allowed to make, because the writes of that plan are the writes
 * the question named. The desk does not classify tools: it does not know which of the
 * calls writes, and it must not pretend to. That answer comes from the application's
 * own catalogue, and only from there.
 */
object ApprovalDesk {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = false
        }

    /**
     * The question the app would show, as the payload of the interruption.
     *
     * [writes] are the calls the human is asked about. [plannedCalls] is the whole
     * plan the question came from, and it defaults to [writes] for the plan that has
     * nothing else in it.
     */
    fun request(
        writes: List<PlannedCall>,
        plannedCalls: List<PlannedCall> = writes,
    ): String {
        val question =
            writes.joinToString("; ") { call ->
                call.name + " " + call.arguments
            }
        return json.encodeToString(
            ApprovalRequest.serializer(),
            ApprovalRequest(
                question = "Approve: " + question,
                calls = writes,
                plannedCalls = plannedCalls,
            ),
        )
    }

    /** The human's answer, as the run's resume value. */
    fun decide(
        payload: String,
        approved: Boolean,
    ): String {
        val request = json.decodeFromString(ApprovalRequest.serializer(), payload)
        return json.encodeToString(
            ApprovalDecision.serializer(),
            ApprovalDecision(approved = approved, calls = request.plannedCalls),
        )
    }
}

/**
 * What the app sees while a run is going on.
 *
 * Spring's own event stream is the source; this is the app-facing shape of it, so the
 * spike measures the work an application would have to do to consume Spring's events
 * rather than the shape of Spring's events.
 */
sealed interface ReviewEvent {
    /** The model produced text. */
    data class ModelText(val text: String) : ReviewEvent

    /** The model asked for a tool. */
    data class ToolCall(val name: String, val arguments: String) : ReviewEvent

    /** A tool failed. */
    data class ToolFailed(val name: String, val error: String) : ReviewEvent

    /** A human is being asked. */
    data class ApprovalRequired(val payload: String) : ReviewEvent

    /** The run finished. */
    data class Completed(val answer: String) : ReviewEvent

    /** The run failed. */
    data class Failed(val error: String) : ReviewEvent
}
