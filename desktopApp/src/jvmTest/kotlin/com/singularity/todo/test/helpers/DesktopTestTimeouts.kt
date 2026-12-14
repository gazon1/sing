package com.singularity.todo.test.helpers

import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import kotlin.time.Duration.Companion.minutes

/**
 * The wall-clock budget of one desktop test body.
 *
 * This is a hang detector, not a latency assertion. A desktop test mounts the
 * whole application and some restore a ten-thousand-row dataset; on a loaded
 * host that can legitimately take longer than `runTest`'s default minute. A
 * body that is still running after five minutes is treated as hung, with the
 * same budget the shared JVM suite already uses for its hang detector.
 */
internal val DESKTOP_TEST_TIMEOUT = 5.minutes

/**
 * The budget for an asynchronous UI condition in a full desktop app.
 *
 * A condition such as "the new sync interval was persisted and re-armed" is a
 * fact the test must see, not a latency claim. The previous ten-second budget
 * expired under the parallel slow population; thirty seconds gives the loaded
 * runner room for the app's dispatch and persistence work while still failing
 * a producer that never answers.
 */
internal const val DESKTOP_CONDITION_TIMEOUT_MS = 30_000L

/**
 * Runs a desktop Compose test with an explicit `runTest` timeout.
 *
 * The convenience desktop runner creates an outer `runTest` with its own
 * one-minute default, so passing a timeout to the inner Compose test cannot
 * extend the real test-body budget. Constructing the test directly keeps the
 * budget in [DESKTOP_TEST_TIMEOUT] instead of inheriting that hidden default.
 */
@OptIn(ExperimentalTestApi::class)
internal fun runDesktopComposeTest(
    width: Int,
    height: Int,
    block: suspend DesktopComposeUiTest.() -> Unit,
) {
    val composeTest =
        DesktopComposeUiTest(
            width = width,
            height = height,
            testTimeout = DESKTOP_TEST_TIMEOUT,
            useStandardTestDispatcherForComposition = true,
        )
    composeTest.runTest {
        composeTest.block()
    }
}
