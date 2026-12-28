package com.singularity.todo.core.adk.graph

import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.core.llm.PlanStepStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The typed ADK graph prototype: what it does, in what order, and what happens when it fails.
 *
 * The claims under test are the ones the spike makes:
 *
 * - the graph runs its steps in a fixed order, whatever the branch;
 * - the branch a node routes to is the branch that runs, and the other one does not;
 * - a failing step ends the run, and the failure reaches the caller rather than being swallowed;
 * - a cancelled run cancels the step that is waiting, rather than leaving it behind;
 * - the graph reports itself in the app's own vocabulary, and nothing of ADK's shape leaks into it.
 *
 * This is the one lane that runs these claims. The graph is the app's own prototype -- the
 * app does not run it yet -- so there is nothing Android-specific in it to prove on the
 * phone: the same claims on a phone would be the same claims, run twice.
 */
@Tag("fast")
class AdkGraphPrototypeTest {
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

    @Test
    fun `the graph runs its steps in order and proposes what it found`() =
        runTest {
            val outcome = prototype().execute(GraphRequest(NOTE_ID))

            assertEquals(
                listOf("read:" + NOTE_ID, "propose:Buy milk,Call the vet"),
                recorder,
                "the graph read the note and then proposed what it found, in that order",
            )
            assertEquals(PROPOSAL_ID, outcome.proposalId)
            assertEquals(2, outcome.proposedCount)
        }

    @Test
    fun `the same graph runs the same steps the same way every time`() =
        runTest {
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

    @Test
    fun `the branch that found nothing proposes nothing`() =
        runTest {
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

    @Test
    fun `the branch that found something does not take the branch that found nothing`() =
        runTest {
            prototype().execute(GraphRequest(NOTE_ID))

            assertEquals(
                1,
                recorder.count { it.startsWith("propose:") },
                "exactly one branch proposed: " + recorder,
            )
        }

    // ─── The failure ───────────────────────────────────────────────────────────────

    @Test
    fun `a failing step ends the run and the failure reaches the caller`() =
        runTest {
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

    @Test
    fun `cancelling the run cancels the step that is waiting`() =
        runTest {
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
        }

    // ─── The vocabulary ────────────────────────────────────────────────────────────

    @Test
    fun `the graph reports its steps in the app's own vocabulary`() =
        runTest {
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

    @Test
    fun `a failed graph ends the turn without completing it`() =
        runTest {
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
