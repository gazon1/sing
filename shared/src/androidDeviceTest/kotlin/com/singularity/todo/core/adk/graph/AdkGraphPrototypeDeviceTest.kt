package com.singularity.todo.core.adk.graph

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The typed ADK graph prototype, running on the phone.
 *
 * ## Why this class exists
 *
 * Robolectric is a JVM with the Android framework shadowed; the phone is the phone. The
 * graph's scenarios live in one place -- [AdkGraphPrototypeScenarios] -- and this class
 * runs them again under the AndroidJUnitRunner, on the device, with the Android build of
 * ADK, of the coroutines and of the app's own types.
 *
 * The method names are plain camelCase, not sentences: a dex file cannot hold a method
 * name with spaces in it, at any dex version, and this class is dexed into the test APK.
 * The claims themselves keep their sentences in the scenario class, where the failures are
 * reported from.
 */
@RunWith(AndroidJUnit4::class)
class AdkGraphPrototypeDeviceTest {
    // ─── The branch that found something ──────────────────────────────────────────

    /** The graph runs its steps in order, proposes once, and answers what it proposed. */
    @Test
    fun theGraphRunsItsStepsInOrderAndProposesWhatItFound() =
        runTest {
            AdkGraphPrototypeScenarios().theGraphRunsItsStepsInOrderAndProposesWhatItFound()
        }

    // ─── The branch that found nothing ────────────────────────────────────────────

    /** The branch that found nothing proposes nothing. */
    @Test
    fun theBranchThatFoundNothingProposesNothing() =
        runTest {
            AdkGraphPrototypeScenarios().theBranchThatFoundNothingProposesNothing()
        }

    // ─── The failure ──────────────────────────────────────────────────────────────

    /** A failing node ends the run, and the failure reaches the caller. */
    @Test
    fun aFailingStepEndsTheRunAndTheFailureReachesTheCaller() =
        runTest {
            AdkGraphPrototypeScenarios().aFailingStepEndsTheRunAndTheFailureReachesTheCaller()
        }

    // ─── The cancellation ─────────────────────────────────────────────────────────

    /** A cancelled run cancels the node that is waiting, and proposes nothing. */
    @Test
    fun cancellingTheRunCancelsTheStepThatIsWaiting() =
        runTest {
            AdkGraphPrototypeScenarios().cancellingTheRunCancelsTheStepThatIsWaiting()
        }
}
