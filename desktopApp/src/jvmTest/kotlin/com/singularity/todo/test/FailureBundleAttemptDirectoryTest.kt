package com.singularity.todo.test

import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.withRetryAttempts
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The attempt directory of the failure bundle (#3431).
 *
 * The attempt directory used to be keyed by the test class and the attempt number
 * alone, and the bundle *deleted* it before it wrote its own artifacts. Two methods
 * of one class therefore shared `attempt-1/`, and the second method's bundle
 * destroyed the first method's diagnostics.
 *
 * This class is the scenario of the issue, run on the real harness: two methods of
 * one class, both failing, each keeping a directory of its own.
 */
@Tag("slow")
@Tag("slow:compose")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@OptIn(ExperimentalTestApi::class)
class FailureBundleAttemptDirectoryTest {
    @BeforeAll
    fun `the class directory starts empty`() {
        // The directories of a previous run are not part of this run: the test
        // counts them.
        File("build/diagnostics/$CLASS_NAME").deleteRecursively()
    }

    @Order(1)
    @Test
    fun `the first failing method keeps a directory of its own`() {
        // One attempt per invocation: the policy of the run is the environment's
        // (CI runs a pull request with two attempts), and the question of this
        // test is the directories of one invocation, not the number of attempts
        // the policy allows.
        withRetryAttempts(1) {
            assertFailsWith<AssertionError> {
                runDesktopAppTest(width = TEST_WINDOW_WIDTH, height = TEST_WINDOW_HEIGHT) {
                    fail("the first failure")
                }
            }
        }

        val attempts = attemptDirs()
        assertEquals(1, attempts.size, "the first method did not leave exactly one attempt directory")
        assertTrue(attempts.single().isDirectory, "the attempt directory is not a directory")
        assertArtifactsPresent(attempts.single())
    }

    @Order(2)
    @Test
    fun `the second failing method keeps a directory of its own`() {
        // A marker in the first method's directory: the bundle of the second method
        // used to delete it, and this file is what proves that it no longer does.
        val first = attemptDirs().single()
        File(first, "marker.txt").writeText("the first method's diagnostics")

        withRetryAttempts(1) {
            assertFailsWith<AssertionError> {
                runDesktopAppTest(width = TEST_WINDOW_WIDTH, height = TEST_WINDOW_HEIGHT) {
                    fail("the second failure")
                }
            }
        }

        val attempts = attemptDirs()
        assertEquals(
            2,
            attempts.size,
            "the two methods of one class shared an attempt directory: " + attempts.joinToString { it.toString() },
        )

        val withMarker = attempts.filter { File(it, "marker.txt").isFile }
        assertEquals(
            1,
            withMarker.size,
            "the first method's diagnostics did not survive the second method's failure",
        )
        assertArtifactsPresent(withMarker.single())
    }

    /**
     * The attempt directories of this class, one per invocation.
     *
     * The layout is `build/diagnostics/<Class>/<invocation>/attempt-N/`, so the
     * attempt directories are the `attempt-1` directories one level below the
     * class directory.
     */
    private fun attemptDirs(): List<File> =
        File("build/diagnostics/$CLASS_NAME")
            .listFiles()
            .orEmpty()
            .filter { it.isDirectory }
            .flatMap { invocation ->
                invocation.listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith("attempt-") }
            }

    /**
     * The artifacts of the bundle, by name.
     *
     * The names are part of the contract of the bundle: the path of the attempt
     * directory changed, the artifacts did not. The screenshots are optional — the
     * suite can be run with `-Dsingularity.test.screenshot=false`.
     */
    private fun assertArtifactsPresent(attemptDir: File) {
        val expected =
            listOf(
                "db-state.txt",
                "kermit.log",
                "coroutines.txt",
                "steps.txt",
                "tree.txt",
                "nodes.txt",
            )
        val screenshotsEnabled = System.getProperty("singularity.test.screenshot") != "false"
        val screenshots = listOf("screenshot.png", "screenshot-annotated.png")

        val missing =
            (expected + if (screenshotsEnabled) screenshots else emptyList())
                .filterNot { File(attemptDir, it).isFile }

        assertTrue(
            missing.isEmpty(),
            "the bundle of " + attemptDir + " is missing " + missing +
                " — the artifact set of the bundle changed",
        )
    }

    private companion object {
        /** The class directory of this test class under `build/diagnostics/`. */
        const val CLASS_NAME = "FailureBundleAttemptDirectoryTest"

        /**
         * The size of the test window.
         *
         * These tests mount the whole application and fail on purpose, and every
         * failure writes a screenshot of the window twice.
         */
        const val TEST_WINDOW_WIDTH = 320
        const val TEST_WINDOW_HEIGHT = 240
    }
}
