package com.singularity.todo.core.adk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * What the boundary does when the call does not go through.
 *
 * The promise of [AdkToolProposalBoundaryTest] is about the calls that succeed: a tool
 * proposes, and the user's data stays as it was. The calls that fail are part of the same
 * promise. A failure that reached the model as a result would tell it that the change was
 * proposed -- and a change nobody proposed is a write. A cancellation that lands at the
 * write would leave the user with half a proposal.
 *
 * These are the app's own failures, and they are checked without a runtime: the tool is
 * the app's own, the failure is the app's own, and the runner only decides how a failure is
 * *worded* for the model -- which is proved in the runner-level smoke test.
 */
@Tag("fast")
class AdkToolFailureBoundaryTest {
    /**
     * A tool that cannot find its target says so, and changes nothing.
     *
     * The model names a task that is not there. The tool cannot do what it was asked, so
     * it says so -- and what it does not do is write anything: a tool that failed and
     * wrote anyway would leave the user with a change they never agreed to and never saw.
     */
    @Test
    fun `a tool that cannot find its target says so and changes nothing`() =
        runTest {
            val world = AdkBoundaryWorld()
            world.seed()
            withProductionToolbox(world) { toolbox ->
                val tool = toolbox.tool("update_task")
                val before = world.rows(Entity.TASKS)

                val answer =
                    tool.execute(
                        mapOf("taskId" to "no-such-task", "title" to "Renamed task").toJsonElement(),
                    )

                assertTrue(
                    answer.contains("error"),
                    "the tool reported no failure: $answer. A tool that cannot do what it was " +
                        "asked has to say so, or the model repeats the call forever.",
                )
                assertEquals(
                    before,
                    world.rows(Entity.TASKS),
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
     * Arguments that do not fit the tool are refused, and change nothing.
     *
     * The model sent a call the tool cannot read -- the field it needs is missing. The
     * tool refuses the arguments rather than making them up, and the refusal is the one
     * thing that reaches the model: a call that half-succeeded would leave the user with
     * a change nobody agreed to.
     */
    @Test
    fun `arguments that do not fit the tool are refused and change nothing`() =
        runTest {
            val world = AdkBoundaryWorld()
            world.seed()
            withProductionToolbox(world) { toolbox ->
                val tool = toolbox.tool("update_task")
                val before = world.rows(Entity.TASKS)

                assertFailsWith<SerializationException> {
                    tool.execute(mapOf("title" to "Renamed task").toJsonElement())
                }

                assertEquals(
                    before,
                    world.rows(Entity.TASKS),
                    "the refused call changed the user's data",
                )
                assertTrue(
                    world.proposals
                        .watchWaitingProposals()
                        .first()
                        .isEmpty(),
                    "the refused call stored a proposal",
                )
            }
        }

    /**
     * A cancelled call stores no proposal and changes nothing.
     *
     * The cancellation arrives while the tool stands at its write -- the one moment
     * where something could have been written and left half written. What has to be
     * true afterwards is that the user's data is the data of before, and that no
     * proposal is waiting: a change that was proposed to a user who never saw the
     * proposal is a change nobody agreed to.
     */
    @Test
    fun `a cancelled call stores no proposal and changes nothing`() =
        runTest {
            val world = AdkBoundaryWorld()
            world.seed()
            withProductionToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")
                val before = world.rows(Entity.TASKS)
                val atTheWrite = CompletableDeferred<Unit>()
                world.proposals.beforeSave = {
                    atTheWrite.complete(Unit)
                    // The tool waits here until the call is cancelled. No clock is
                    // involved: the test cancels the call when it knows the tool has
                    // reached this point.
                    awaitCancellation()
                }

                val call =
                    launch {
                        tool.execute(mapOf("title" to "Buy milk").toJsonElement())
                    }

                atTheWrite.await()
                call.cancelAndJoin()

                assertTrue(
                    call.isCancelled,
                    "the cancelled call ended without a cancellation; it carried on and " +
                        "finished the write the user never asked for",
                )
                assertEquals(
                    before,
                    world.rows(Entity.TASKS),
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
