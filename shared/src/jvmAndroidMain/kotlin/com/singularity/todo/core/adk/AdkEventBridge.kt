package com.singularity.todo.core.adk

import com.google.adk.kt.events.Event
import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.core.llm.ToolCallStatus
import com.singularity.todo.core.llm.toolCallSummary

/**
 * ADK's events, as the app's own [AgentEvent]s.
 *
 * The app's vocabulary is four kinds of thing: text as it arrives, a tool call and where it got
 * to, the plan, and the end of the turn. ADK has more kinds than that, and the mapping is:
 *
 * - a text part becomes a text delta, whenever it arrives — partial or not;
 * - a function call in a final event becomes a running tool call, and the function response that
 *   follows it becomes the same call completed or failed;
 * - a plan event has no counterpart: the app's plan is the agent's own, and ADK does not carry one;
 * - the end of the turn is not an event in ADK either — it is the end of the run, and the run is
 *   what says the turn finished (see [AdkTextGen]).
 *
 * The bridge remembers the calls it has seen, because ADK reports a call and its result in two
 * separate events, and the app's contract asks for one call with a status that changes.
 */
internal class AdkEventBridge {
    private val calls = mutableMapOf<String, String>()
    private var streamedText = false

    /** The app's events for one ADK event. */
    fun map(event: Event): List<AgentEvent> {
        val parts = event.content?.parts.orEmpty()
        val events = mutableListOf<AgentEvent>()

        if (event.partial) {
            // A partial event is a chunk of the answer on its way. The app counts text as an
            // addition, and a chunk is an addition.
            for (part in parts) {
                part.text?.takeIf { it.isNotEmpty() }?.let { text ->
                    events += AgentEvent.TextDelta(text)
                    streamedText = true
                }
            }
        } else {
            // The closing event of a streamed turn repeats the whole text of that turn — ADK keeps
            // the text of a streamed turn in the closing event only. The text was already
            // delivered as deltas, and the app counts text as an addition: a text that arrived
            // twice would be read twice.
            val repeated = streamedText
            streamedText = false
            if (!repeated) {
                for (part in parts) {
                    part.text?.takeIf { it.isNotEmpty() }?.let { text ->
                        events += AgentEvent.TextDelta(text)
                    }
                }
            }
        }

        // A partial event is a chunk of a call that is still arriving: ADK does not execute it,
        // and neither does the app's contract — a call that has not arrived is not a call.
        if (!event.partial) {
            for (call in parts.mapNotNull { it.functionCall }) {
                val id = call.id.orEmpty()
                val summary = toolCallSummary(call.name, call.args.toJsonElement().toString())
                calls[id] = summary
                events +=
                    AgentEvent.ToolCallUpdated(
                        id = id,
                        name = call.name,
                        status = ToolCallStatus.RUNNING,
                        summary = summary,
                    )
            }
        }

        for (response in parts.mapNotNull { it.functionResponse }) {
            val id = response.id.orEmpty()
            val summary = calls.remove(id)
            val failed = response.response.containsKey("error")
            events +=
                AgentEvent.ToolCallUpdated(
                    id = id,
                    name = response.name,
                    status = if (failed) ToolCallStatus.FAILED else ToolCallStatus.COMPLETED,
                    summary = summary,
                )
        }

        return events
    }
}
