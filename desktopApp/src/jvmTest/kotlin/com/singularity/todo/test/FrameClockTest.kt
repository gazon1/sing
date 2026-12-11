package com.singularity.todo.test

import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.test.helpers.Artifact
import com.singularity.todo.test.helpers.FailureBundle
import com.singularity.todo.test.helpers.FailureBundleCollector
import com.singularity.todo.test.helpers.restoreFrameClock
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import com.singularity.todo.test.helpers.withRestoredFrameClock
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The frame clock of the failure path (#3430).
 *
 * The failure path freezes `mainClock.autoAdvance` to photograph the last frame and
 * never restored it. The harness retries inside the same receiver, so the next
 * attempt inherited the frozen clock: a flow that waits for a frame never gets one,
 * and the retry fails for a reason the diagnostics introduced — and the retry is the
 * attempt the report shows.
 *
 * The rules the restore follows:
 * - it restores the value it **found**, not a value of its own;
 * - it restores on the failure path as well as on the success path;
 * - it does not advance the clock — the frame is photographed, not played;
 * - a failing restore is reported and never replaces the throwable in flight.
 */
@Tag("slow")
@Tag("slow:compose")
@OptIn(ExperimentalTestApi::class)
class FrameClockTest {
    @Test
    fun `the next attempt sees the frame clock as it was`() {
        val seen = mutableListOf<Boolean>()

        withAttempts(2) {
            assertFailsWith<AssertionError> {
                runDesktopAppTest(width = TEST_WINDOW_WIDTH, height = TEST_WINDOW_HEIGHT) {
                    seen += mainClock.autoAdvance
                    fail("the failure")
                }
            }
        }

        assertEquals(2, seen.size, "the harness did not retry, so this test proved nothing")
        assertTrue(
            seen.all { it },
            "an attempt inherited a frozen frame clock: " + seen,
        )
    }

    @Test
    fun `the restore puts back the value it found`() {
        var restored: Boolean? = null

        restoreFrameClock(
            autoAdvance = false,
            restore = { restored = it },
            report = { },
        )

        assertEquals(false, restored, "the restore put back a value of its own")
    }

    @Test
    fun `a failing restore is reported and does not throw`() {
        val reported = mutableListOf<Throwable>()

        restoreFrameClock(
            autoAdvance = true,
            restore = { error("the restore failed") },
            report = { reported += it },
        )

        assertEquals(1, reported.size, "the failed restore was not reported")
        assertEquals("the restore failed", reported.single().message)
    }

    @Test
    fun `a failing restore does not replace the original failure`() {
        val original = AssertionError("the original failure")
        val reported = mutableListOf<Throwable>()

        var thrown: AssertionError? = null
        runIsolatedComposeTest {
            thrown =
                assertFailsWith<AssertionError> {
                    withRestoredFrameClock<Unit>(
                        autoAdvance = true,
                        restore = { error("the restore failed") },
                        report = { reported += it },
                    ) {
                        throw original
                    }
                }
        }

        assertSame(original, thrown, "the failed restore replaced the failure in flight")
        assertEquals(1, reported.size, "the failed restore was not reported")
    }

    @Test
    fun `the bundle still captures with a frozen clock`() {
        // The restore is not a change of the capture: the screenshot is still
        // taken with a frozen clock, so the last composed frame is the one that
        // gets photographed.
        val observed = mutableListOf<Boolean>()

        val collector =
            FailureBundleCollector { dirs, testInstance, app, attempt, kermitBuffer, steps, highlightTag ->
                FailureBundle.capture(
                    dirs = dirs,
                    testInstance = testInstance,
                    app = app,
                    attempt = attempt,
                    kermitBuffer = kermitBuffer,
                    steps = steps,
                    highlightTag = highlightTag,
                    artifacts =
                        listOf(
                            Artifact("clock-probe.txt") { observed += testInstance.mainClock.autoAdvance },
                        ),
                )
            }

        assertFailsWith<AssertionError> {
            runDesktopAppTest(
                width = TEST_WINDOW_WIDTH,
                height = TEST_WINDOW_HEIGHT,
                bundleCollector = collector,
            ) {
                fail("the failure")
            }
        }

        assertEquals(1, observed.size, "the bundle was not collected: " + observed)
        assertEquals(false, observed.single(), "the bundle captured with a running clock")
    }

    /** Runs [block] with the retry policy of the harness set to [count] attempts. */
    private fun <T> withAttempts(
        count: Int,
        block: () -> T,
    ): T {
        val previous = System.getProperty("retry.maxAttempts")
        System.setProperty("retry.maxAttempts", count.toString())
        return try {
            block()
        } finally {
            if (previous == null) {
                System.clearProperty("retry.maxAttempts")
            } else {
                System.setProperty("retry.maxAttempts", previous)
            }
        }
    }

    private companion object {
        /**
         * The size of the test window.
         *
         * The test mounts the whole application and fails on purpose, and every
         * failure writes a screenshot of the window twice.
         */
        const val TEST_WINDOW_WIDTH = 320
        const val TEST_WINDOW_HEIGHT = 240
    }
}
