package com.singularity.todo.core.adk.graph

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test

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
 * The checks themselves live in [AdkGraphPrototypeScenarios]: the same claims are executed
 * on the JVM, on the Android artifact under Robolectric and on the phone, and a check that
 * drifts between the lanes is a check that only one lane has.
 */
@Tag("fast")
class AdkGraphPrototypeTest {
    // ─── The order ─────────────────────────────────────────────────────────────────

    @Test
    fun `the graph runs its steps in order and proposes what it found`() =
        runTest {
            AdkGraphPrototypeScenarios().theGraphRunsItsStepsInOrderAndProposesWhatItFound()
        }

    @Test
    fun `the same graph runs the same steps the same way every time`() =
        runTest {
            AdkGraphPrototypeScenarios().theSameGraphRunsTheSameStepsTheSameWayEveryTime()
        }

    // ─── The branch ────────────────────────────────────────────────────────────────

    @Test
    fun `the branch that found nothing proposes nothing`() =
        runTest {
            AdkGraphPrototypeScenarios().theBranchThatFoundNothingProposesNothing()
        }

    @Test
    fun `the branch that found something does not take the branch that found nothing`() =
        runTest {
            AdkGraphPrototypeScenarios().theBranchThatFoundSomethingDoesNotTakeTheBranchThatFoundNothing()
        }

    // ─── The failure ───────────────────────────────────────────────────────────────

    @Test
    fun `a failing step ends the run and the failure reaches the caller`() =
        runTest {
            AdkGraphPrototypeScenarios().aFailingStepEndsTheRunAndTheFailureReachesTheCaller()
        }

    // ─── The cancellation ──────────────────────────────────────────────────────────

    @Test
    fun `cancelling the run cancels the step that is waiting`() =
        runTest {
            AdkGraphPrototypeScenarios().cancellingTheRunCancelsTheStepThatIsWaiting()
        }

    // ─── The vocabulary ────────────────────────────────────────────────────────────

    @Test
    fun `the graph reports its steps in the app's own vocabulary`() =
        runTest {
            AdkGraphPrototypeScenarios().theGraphReportsItsStepsInTheAppsOwnVocabulary()
        }

    @Test
    fun `a failed graph ends the turn without completing it`() =
        runTest {
            AdkGraphPrototypeScenarios().aFailedGraphEndsTheTurnWithoutCompletingIt()
        }
}
