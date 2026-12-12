package com.singularity.todo.test.helpers

import io.qameta.allure.AllureLifecycle
import io.qameta.allure.FileSystemResultsWriter
import io.qameta.allure.model.TestResult
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The bundle reaches Allure as the files that exist, under their own media types,
 * and they belong to the testcase the lifecycle is running.
 *
 * The lifecycle is passed in rather than taken from `Allure.getLifecycle()`, so the
 * contract is checked against a writer in a temp directory and not against whatever
 * the JUnit adapter is doing in the same JVM.
 */
@Tag("fast")
class AllureFailureAttachmentsTest {
    @Test
    fun `attaches existing artifacts to the running testcase`(
        @TempDir dir: Path,
    ) {
        val results = dir.resolve("allure-results")
        val lifecycle = AllureLifecycle(FileSystemResultsWriter(results))
        val bundle = FailureBundle("AllureFailureAttachmentsTest", 3, dir.resolve("attempt-3").toFile())
        bundle.outputDir.mkdirs()
        bundle.screenshotFile.writeBytes(byteArrayOf(1, 2, 3))
        bundle.stepsFile.writeText("1. open the agenda")

        lifecycle.scheduleTestCase(TestResult().setUuid("testcase"))
        lifecycle.startTestCase("testcase")
        bundle.attachToAllure(lifecycle)
        lifecycle.stopTestCase("testcase")
        lifecycle.writeTestCase("testcase")

        val json = resultJson(results).readText()
        assertContains(json, "screenshot.png")
        assertContains(json, "image/png")
        assertContains(json, "steps.txt")
        assertContains(json, "text/plain")
        assertFalse(json.contains("db-state.txt"), "a missing artifact was attached: $json")
        assertEquals(
            2,
            results.toFile().listFiles()!!.count { file -> file.name.contains("-attachment.") },
            "only the two existing artifacts should be attached",
        )
    }

    /**
     * An ordinary failure of one attachment does not stop the next one.
     *
     * The attachments are best-effort: a file that cannot be read is a gap in
     * the report, and the report of the test still goes out. A cancellation and
     * an interrupt are not ordinary failures — they reach the caller.
     */
    @Test
    fun `an ordinary failure of one attachment leaves the next one attached`(
        @TempDir dir: Path,
    ) {
        val results = dir.resolve("allure-results")
        val lifecycle = AllureLifecycle(FileSystemResultsWriter(results))
        val bundle = FailureBundle("AllureFailureAttachmentsTest", 3, dir.resolve("attempt-3").toFile())
        bundle.outputDir.mkdirs()
        bundle.screenshotFile.writeBytes(byteArrayOf(1, 2, 3))
        // The first artifact of the bundle: it cannot be read any more, and
        // the read fails the way a file that is gone fails.
        bundle.screenshotFile.setReadable(false, false)
        assumeTrue(
            !bundle.screenshotFile.canRead(),
            "the file cannot be made unreadable for this user — the failure cannot be provoked",
        )
        bundle.stepsFile.writeText("1. open the agenda")

        lifecycle.scheduleTestCase(TestResult().setUuid("testcase"))
        lifecycle.startTestCase("testcase")
        bundle.attachToAllure(lifecycle)
        lifecycle.stopTestCase("testcase")
        lifecycle.writeTestCase("testcase")

        val json = resultJson(results).readText()
        assertTrue(
            json.contains("steps.txt"),
            "the attachment after the failed one was not attached: $json",
        )
        assertEquals(
            1,
            results.toFile().listFiles()!!.count { file -> file.name.contains("-attachment.") },
            "only the artifact that could be read should be attached",
        )
    }

    private fun resultJson(results: Path) =
        results.toFile().listFiles { file -> file.name.endsWith("-result.json") }!!.single()
}
