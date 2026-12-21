package com.singularity.todo.test

import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.test.helpers.Artifact
import com.singularity.todo.test.helpers.DiagnosticsDirs
import com.singularity.todo.test.helpers.FailureBundle
import com.singularity.todo.test.helpers.FailureBundleCollector
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.withRetryAttempts
import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The failure bundle's error handling, on the real harness (#3432).
 *
 * The bundle exists to explain a failure. Two of its habits could replace the
 * failure it was asked to explain: an artifact that failed loudly enough to be
 * swallowed into a `Result.failure`, and a directory preparation that ran outside
 * the guarded collection — so a filesystem error there escaped `capture()` and
 * became the test's failure.
 *
 * The unit-level rules of the collection are in `FailureBundleCollectionTest`; this
 * class proves them where it matters — on the harness, with the test's own failure
 * on the line.
 */
@Tag("slow")
@Tag("slow:compose")
@OptIn(ExperimentalTestApi::class)
class FailureBundleErrorHandlingTest {
    @Test
    fun `an ordinary failure in one artifact leaves the test failure untouched`() {
        val failure =
            assertFailsWith<AssertionError> {
                runDesktopAppTest(
                    width = TEST_WINDOW_WIDTH,
                    height = TEST_WINDOW_HEIGHT,
                    bundleCollector = failingArtifactCollector(),
                ) {
                    fail(THE_ORIGINAL_FAILURE)
                }
            }

        assertEquals(THE_ORIGINAL_FAILURE, failure.message, "the bundle replaced the test's own failure")

        val reported = failure.suppressed.filter { it.message?.contains("boom.txt") == true }
        assertTrue(
            reported.isNotEmpty(),
            "the failed artifact was not reported: " + failure.suppressed.joinToString { it.message.orEmpty() },
        )
        assertTrue(
            reported.any { it.cause is IllegalStateException },
            "the reported artifact carried no cause: " + reported.joinToString { it.toString() },
        )
    }

    @Test
    fun `a cancellation raised by a bundle operation reaches the caller`() {
        val cancellation =
            assertFailsWith<CancellationException> {
                runDesktopAppTest(
                    width = TEST_WINDOW_WIDTH,
                    height = TEST_WINDOW_HEIGHT,
                    bundleCollector = throwingCollector { throw CancellationException("the bundle was cancelled") },
                ) {
                    fail(THE_ORIGINAL_FAILURE)
                }
            }

        assertEquals("the bundle was cancelled", cancellation.message)
    }

    @Test
    fun `an error raised by a bundle operation reaches the caller`() {
        val error =
            assertFailsWith<StackOverflowError> {
                runDesktopAppTest(
                    width = TEST_WINDOW_WIDTH,
                    height = TEST_WINDOW_HEIGHT,
                    bundleCollector = throwingCollector { throw StackOverflowError("the bundle failed") },
                ) {
                    fail(THE_ORIGINAL_FAILURE)
                }
            }

        assertEquals("the bundle failed", error.message)
    }

    @Test
    fun `a failing directory preparation does not replace the test failure`() {
        // A regular file where the diagnostics tree should be: every directory
        // creation below it fails, which is the filesystem error the issue is about.
        val blocker = File("build/diagnostics/sabotage-blocker")
        blocker.parentFile.mkdirs()
        blocker.writeText("this is a file, not a directory")

        try {
            val sabotaged = DiagnosticsDirs("Sabotaged", root = blocker)
            val collector =
                FailureBundleCollector { _, testInstance, app, attempt, kermitBuffer, steps, highlightTag ->
                    FailureBundle.capture(sabotaged, testInstance, app, attempt, kermitBuffer, steps, highlightTag)
                }

            val failure =
                assertFailsWith<AssertionError> {
                    runDesktopAppTest(
                        width = TEST_WINDOW_WIDTH,
                        height = TEST_WINDOW_HEIGHT,
                        bundleCollector = collector,
                    ) {
                        fail(THE_ORIGINAL_FAILURE)
                    }
                }

            assertEquals(THE_ORIGINAL_FAILURE, failure.message, "the directory preparation replaced the test's failure")
            assertTrue(
                failure.suppressed.any { it.message?.contains("attempt directory") == true },
                "the failed directory preparation was not reported: " +
                    failure.suppressed.joinToString { it.message.orEmpty() },
            )
        } finally {
            blocker.delete()
        }
    }

    @Test
    fun `a foreign attempt directory is refused and nothing is written into it`() {
        // A directory of somebody else's: it exists, it holds a file of
        // somebody else's, and it carries no owner marker of ours.
        val root = createTempDirectory("foreign-attempt").toFile()
        val foreign = DiagnosticsDirs("ForeignOwner", invocationId = "somebody-else", root = root)
        val foreignAttempt = foreign.attemptDir(1)
        foreignAttempt.mkdirs()
        val marker = File(foreignAttempt, "marker.txt")
        marker.writeText(THE_FOREIGN_MARKER)

        try {
            val collector =
                FailureBundleCollector { _, testInstance, app, attempt, kermitBuffer, steps, highlightTag ->
                    FailureBundle.capture(foreign, testInstance, app, attempt, kermitBuffer, steps, highlightTag)
                }

            val failure =
                // One attempt: the policy of the run is the environment's (CI runs
                // a pull request with two attempts), and a retry would get a
                // directory of its own — the refusal of the foreign one is what
                // this test is about, and the failure the caller sees is the one
                // of the last attempt.
                withRetryAttempts(1) {
                    assertFailsWith<AssertionError> {
                        runDesktopAppTest(
                            width = TEST_WINDOW_WIDTH,
                            height = TEST_WINDOW_HEIGHT,
                            bundleCollector = collector,
                        ) {
                            fail(THE_ORIGINAL_FAILURE)
                        }
                    }
                }

            assertEquals(THE_ORIGINAL_FAILURE, failure.message, "the refused directory replaced the test's failure")
            assertTrue(
                failure.suppressed.any { it.message?.contains("attempt directory") == true },
                "the refused directory was not reported: " +
                    failure.suppressed.joinToString { it.message.orEmpty() },
            )

            val written =
                foreignAttempt
                    .listFiles()
                    .orEmpty()
                    .map { it.name }
                    .sorted()
            assertEquals(
                listOf("marker.txt"),
                written,
                "the bundle wrote into a directory that belongs to somebody else: " + written,
            )
            assertEquals(
                THE_FOREIGN_MARKER,
                marker.readText(),
                "the file of somebody else was touched",
            )
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * A collector whose one artifact fails with an ordinary exception.
     *
     * The other artifacts of the bundle are not collected here on purpose: the
     question is what an ordinary failure does to the *test's* failure, and a
     second screenshot would only make the test slower.
     */
    private fun failingArtifactCollector(): FailureBundleCollector =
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
                        Artifact("boom.txt") { throw IllegalStateException("the artifact failed") },
                    ),
            )
        }

    /** A collector that fails with the throwable [failure]. */
    private fun throwingCollector(failure: () -> Throwable): FailureBundleCollector =
        FailureBundleCollector { _, _, _, _, _, _, _ -> throw failure() }

    private companion object {
        /**
         * The size of the test window.
         *
         * These tests mount the whole application and fail on purpose, and every
         * failure writes a screenshot of the window twice. At the usual 1024x768
         * that capture costs more than the whole rest of the test.
         */
        const val TEST_WINDOW_WIDTH = 320
        const val TEST_WINDOW_HEIGHT = 240

        /** The message of the failure the test body raises on purpose. */
        const val THE_ORIGINAL_FAILURE = "the original failure"

        /** The content of the file that belongs to the other invocation. */
        const val THE_FOREIGN_MARKER = "the other invocation's diagnostics"
    }
}
