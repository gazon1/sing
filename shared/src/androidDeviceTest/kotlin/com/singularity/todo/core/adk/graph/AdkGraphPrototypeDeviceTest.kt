package com.singularity.todo.core.adk.graph

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The typed ADK graph prototype, running on the phone.
 *
 * ## Why this class exists, and why it is small
 *
 * Robolectric is a JVM with the Android framework shadowed; the phone is the phone. The
 * graph's scenarios live in one place -- [AdkGraphPrototypeScenarios] -- and the full set
 * runs in the JVM lane, where the whole graph is proved: the ordered branch, the empty
 * branch, the failing node and the cancelled run.
 *
 * What the phone adds is the runtime: the ADK build for Android, the workflow DSL and the
 * coroutines, all built for Android. A graph can compile for Android and still fail to run
 * there, so two scenarios run here -- the one that walks the whole graph, and the one that
 * cancels a run -- and the rest are the JVM lane's, where they are proved in full.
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

    // ─── The cancellation ─────────────────────────────────────────────────────────

    /** A cancelled run cancels the node that is waiting, and proposes nothing. */
    @Test
    fun cancellingTheRunCancelsTheStepThatIsWaiting() =
        runTest {
            AdkGraphPrototypeScenarios().cancellingTheRunCancelsTheStepThatIsWaiting()
        }
}
