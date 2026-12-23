package com.singularity.todo.core.adk.graph

import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The typed ADK graph prototype, running on the Android artifact.
 *
 * ## Why this class exists
 *
 * The graph's scenarios live in one place -- [AdkGraphPrototypeScenarios] -- and this class
 * runs them again under Robolectric. The JVM lane proves the graph's logic on the JVM artifact;
 * this lane proves the same scenarios on the Android artifact, in an Android runtime: the
 * ADK runner, the workflow DSL, the coroutines and the app's own types, all built for
 * Android.
 *
 * A compile of the Android variant is not that proof: the graph could compile for Android
 * and still fail to run there. These are the claims the spike makes -- the ordered branch,
 * the empty branch, the failing node and the cancelled run -- and each of them is executed
 * here, on the Android build of the very same code.
 *
 * The scenarios are not copied: they are called. One implementation of the checks, three
 * runtimes -- a check that drifts between the lanes is a check that only one lane has.
 */
@RunWith(RobolectricTestRunner::class)
class AdkGraphPrototypeAndroidTest {
    // ─── The branch that found something ──────────────────────────────────────────

    /** The graph runs its steps in order, proposes once, and answers what it proposed. */
    @Test
    fun the_graph_runs_its_steps_in_order_and_proposes_what_it_found() =
        runTest {
            AdkGraphPrototypeScenarios().theGraphRunsItsStepsInOrderAndProposesWhatItFound()
        }

    /** The graph reports itself in the app's own vocabulary. */
    @Test
    fun the_graph_reports_its_steps_in_the_apps_own_vocabulary() =
        runTest {
            AdkGraphPrototypeScenarios().theGraphReportsItsStepsInTheAppsOwnVocabulary()
        }

    // ─── The branch that found nothing ────────────────────────────────────────────

    /** The branch that found nothing proposes nothing. */
    @Test
    fun the_branch_that_found_nothing_proposes_nothing() =
        runTest {
            AdkGraphPrototypeScenarios().theBranchThatFoundNothingProposesNothing()
        }

    // ─── The failure ──────────────────────────────────────────────────────────────

    /** A failing node ends the run, and the failure reaches the caller. */
    @Test
    fun a_failing_step_ends_the_run_and_the_failure_reaches_the_caller() =
        runTest {
            AdkGraphPrototypeScenarios().aFailingStepEndsTheRunAndTheFailureReachesTheCaller()
        }

    // ─── The cancellation ─────────────────────────────────────────────────────────

    /** A cancelled run cancels the node that is waiting, and proposes nothing. */
    @Test
    fun cancelling_the_run_cancels_the_step_that_is_waiting() =
        runTest {
            AdkGraphPrototypeScenarios().cancellingTheRunCancelsTheStepThatIsWaiting()
        }
}
