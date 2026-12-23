package com.singularity.todo.core.adk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the boundary does when the call does not go through.
 *
 * The promise of [AdkToolProposalBoundaryTest] is about the calls that succeed: a tool
 * proposes, and the user's data stays as it was. The calls that fail are part of the
 * same promise. A failure that reaches the model as a result would tell it that the
 * change was proposed -- and a change nobody proposed is a write. A cancellation that
 * lands at the write would leave the user with half a proposal.
 *
 * The tools are the app's own, reached through the app's own ADK path, exactly as in
 * the boundary test: the difference here is what the call does before it succeeds.
 */
@Tag("fast")
class AdkToolFailureBoundaryTest {
    /**
     * A tool that fails is answered with an error, and nothing is changed.
     *
     * The model sends arguments the tool cannot read -- the task it names is missing.
     * The tool fails, and the failure has to cross the boundary as a failure: an
     * answer that says "here is the result" would tell the model the change was
     * proposed, and a change nobody proposed is a write.
     *
     * The failure is also not allowed to be swallowed: the run that carried it is
     * still a run that reached the tool, and the model's answer says what went wrong.
     */
    @Test
    fun `a tool that fails is answered with an error and changes nothing`() =
        runTest {
            val world = AdkBoundaryWorld()
            world.seed()
            withProductionToolbox(world) { toolbox ->
                val tool = toolbox.tool("update_task")
                val before = world.snapshot()

                // The task the request names is not there: the tool cannot read the
                // arguments and fails on them.
                val run =
                    runAdkToolCall(
                        tool,
                        mapOf("title" to "Renamed task"),
                    )

                assertTrue(
                    run.events.any { event -> event.calledTool(tool.name) },
                    "${tool.name} was never called; the run did not reach the tool",
                )
                assertNull(
                    run.failure,
                    "the run of ${tool.name} failed: ${run.failure?.message}. A failed tool call " +
                        "is an answer to the model, not the end of the run.",
                )
                val answer =
                    assertNotNull(
                        run.events.answerFor(tool.name),
                        "${tool.name} was never answered; the failure was swallowed",
                    )
                assertTrue(
                    answer.response.containsKey("error"),
                    "the failed call was answered with something else: ${answer.response}. " +
                        "A failure that reaches the model as a result is a failure that is masked.",
                )
                assertFalse(
                    answer.carriesResult(),
                    "the failed call carried the tool's result: ${answer.response}",
                )
                assertEquals(
                    before,
                    world.snapshot(),
                    "the failed call changed the user's data",
                )
                assertTrue(
                    world.proposals
                        .watchWaitingProposals()
                        .first()
                        .isEmpty(),
                    "the failed call stored a proposal",
                )
            }
        }

    /**
     * A cancelled agent call leaves the data and the proposals as they were.
     *
     * The cancellation arrives while the tool stands at its write -- the one moment
     * where something could have been written and left half written. What has to be
     * true afterwards is that the user's data is the data of before, and that no
     * proposal is waiting: a change that was proposed to a user who never saw the
     * proposal is a change nobody agreed to.
     */
    @Test
    fun `a cancelled agent call stores no proposal and changes nothing`() =
        runTest {
            val world = AdkBoundaryWorld()
            world.seed()
            withProductionToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")
                val before = world.snapshot()
                val atTheWrite = CompletableDeferred<Unit>()
                world.proposals.beforeSave = {
                    atTheWrite.complete(Unit)
                    // The tool waits here until the run is cancelled. No clock is
                    // involved: the test cancels the run when it knows the tool has
                    // reached this point.
                    awaitCancellation()
                }
                val outcome = CompletableDeferred<Throwable?>()

                val run =
                    launch {
                        val failure =
                            try {
                                runAdkSession(
                                    toolbox = listOf(tool),
                                    script =
                                        listOf(
                                            toolCall("create_task", mapOf("title" to "Buy milk"), id = "call-1"),
                                            doneAnswer(),
                                        ),
                                )
                                null
                            } catch (cancelled: CancellationException) {
                                cancelled
                            }
                        outcome.complete(failure)
                    }

                atTheWrite.await()
                run.cancel()
                run.join()

                val failure = outcome.await()
                assertTrue(
                    failure is CancellationException,
                    "the cancelled run ended with $failure instead of a cancellation",
                )
                assertEquals(
                    before,
                    world.snapshot(),
                    "the cancelled call changed the user's data",
                )
                assertTrue(
                    world.proposals
                        .watchWaitingProposals()
                        .first()
                        .isEmpty(),
                    "the cancelled call left a proposal behind; the user was never asked",
                )
            }
        }
}
