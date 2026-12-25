package com.singularity.todo.core.adk.graph

import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.core.llm.PlanStepStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The graph's claims, written once and run in three runtimes.
 *
 * The checks live here rather than in a test class because the same claims have to be
 * executed on the JVM, on the Android artifact under Robolectric, and on the phone under
 * the AndroidJUnitRunner. One implementation of the checks, three runtimes: a check that
 * drifts between the lanes is a check that only one lane has.
 *
 * The names are plain camelCase on purpose. The phone's dexer cannot represent a method
 * name with spaces in it -- at any dex version -- and this file is compiled into the
 * device lane, where the test methods themselves have to be dex-safe.
 */
internal class AdkGraphPrototypeScenarios {
    private val recorder = mutableListOf<String>()

    private var actions: List<String> = listOf("Buy milk", "Call the vet")
    private var failure: Throwable? = null

    private val source =
        object : GraphActionSource {
            override suspend fun actions(noteId: String): List<String> {
                recorder += "read:$noteId"
                failure?.let { throw it }
                return actions
            }
        }

    private val sink =
        object : GraphProposalSink {
            override suspend fun propose(titles: List<String>): String {
                recorder += "propose:" + titles.joinToString(",")
                return PROPOSAL_ID
            }
        }

    private fun prototype() = AdkGraphPrototype(source, sink)

    // ─── The order ─────────────────────────────────────────────────────────────────

    suspend fun theGraphRunsItsStepsInOrderAndProposesWhatItFound() {
        val outcome = prototype().execute(GraphRequest(NOTE_ID))

        assertEquals(
            listOf("read:" + NOTE_ID, "propose:Buy milk,Call the vet"),
            recorder,
            "the graph read the note and then proposed what it found, in that order",
        )
        assertEquals(PROPOSAL_ID, outcome.proposalId)
        assertEquals(2, outcome.proposedCount)
    }

    suspend fun theSameGraphRunsTheSameStepsTheSameWayEveryTime() {
        val first = prototype().execute(GraphRequest(NOTE_ID))
        val second = prototype().execute(GraphRequest(NOTE_ID))

        assertEquals(first, second)
        assertEquals(
            listOf(
                "read:" + NOTE_ID,
                "propose:Buy milk,Call the vet",
                "read:" + NOTE_ID,
                "propose:Buy milk,Call the vet",
            ),
            recorder,
            "the graph is deterministic: the same request runs the same steps in the same order",
        )
    }

    // ─── The branch ────────────────────────────────────────────────────────────────

    suspend fun theBranchThatFoundNothingProposesNothing() {
        actions = emptyList()

        val outcome = prototype().execute(GraphRequest(NOTE_ID))

        assertEquals(
            listOf("read:" + NOTE_ID),
            recorder,
            "the branch that found nothing never reaches the proposing step",
        )
        assertNull(outcome.proposalId)
        assertEquals(0, outcome.proposedCount)
    }

    suspend fun theBranchThatFoundSomethingDoesNotTakeTheBranchThatFoundNothing() {
        prototype().execute(GraphRequest(NOTE_ID))

        assertEquals(
            1,
            recorder.count { it.startsWith("propose:") },
            "exactly one branch proposed: " + recorder,
        )
    }

    // ─── The failure ───────────────────────────────────────────────────────────────

    suspend fun aFailingStepEndsTheRunAndTheFailureReachesTheCaller() {
        failure = IllegalStateException("the note cannot be read")

        val thrown = assertFailsWith<Exception> { prototype().execute(GraphRequest(NOTE_ID)) }

        assertTrue(
            thrown.messages().contains("the note cannot be read"),
            "the failure the step raised reached the caller: " + thrown.messages(),
        )
        assertEquals(
            listOf("read:" + NOTE_ID),
            recorder,
            "the run stopped at the failing step and did not go on to propose",
        )
    }

    // ─── The cancellation ──────────────────────────────────────────────────────────

    suspend fun cancellingTheRunCancelsTheStepThatIsWaiting() =
        coroutineScope {
            val started = CompletableDeferred<Unit>()
            val waiting =
                object : GraphActionSource {
                    override suspend fun actions(noteId: String): List<String> {
                        recorder += "read:" + noteId
                        started.complete(Unit)
                        awaitCancellation()
                    }
                }

            val job = launch { AdkGraphPrototype(waiting, sink).execute(GraphRequest(NOTE_ID)) }
            started.await()
            job.cancelAndJoin()

            assertTrue(job.isCancelled, "the run was cancelled")
            assertEquals(
                listOf("read:" + NOTE_ID),
                recorder,
                "the cancelled step did not go on to propose",
            )
        }

    // ─── The vocabulary ────────────────────────────────────────────────────────────

    suspend fun theGraphReportsItsStepsInTheAppsOwnVocabulary() {
        val events = prototype().stream(GraphRequest(NOTE_ID)).toList()

        assertEquals(
            listOf(
                "Find the actions in the note",
                "Propose the actions as tasks",
                "Report what was proposed",
            ),
            completedTitles(events),
            "the plan the reader sees names the steps in the order the graph ran them",
        )
        assertEquals(
            AgentEvent.TextDelta("Proposed 2 task(s)."),
            events.filterIsInstance<AgentEvent.TextDelta>().single(),
            "the result is the app's own text",
        )
        assertEquals(AgentEvent.TurnCompleted, events.last(), "the turn ended")
    }

    suspend fun aFailedGraphEndsTheTurnWithoutCompletingIt() {
        failure = IllegalStateException("the note cannot be read")

        val thrown = assertFailsWith<Exception> { prototype().stream(GraphRequest(NOTE_ID)).toList() }

        assertTrue(
            thrown.messages().contains("the note cannot be read"),
            "the failure reached the reader: " + thrown.messages(),
        )
    }

    // ─── Fixtures ─────────────────────────────────────────────────────────────────

    /** The titles of the plan steps that reached the completed state, in the order they did. */
    private fun completedTitles(events: List<AgentEvent>): List<String> {
        val seen = mutableListOf<String>()
        for (event in events.filterIsInstance<AgentEvent.PlanUpdated>()) {
            for (step in event.steps) {
                if (step.status == PlanStepStatus.COMPLETED && step.title !in seen) {
                    seen += step.title
                }
            }
        }
        return seen
    }

    /** The messages of an exception and of everything that caused it. */
    private fun Throwable.messages(): List<String> {
        val messages = mutableListOf<String>()
        var current: Throwable? = this
        while (current != null) {
            current.message?.let { messages += it }
            current = current.cause
        }
        return messages
    }

    private companion object {
        const val NOTE_ID = "note-1"
        const val PROPOSAL_ID = "proposal-1"
    }
}
