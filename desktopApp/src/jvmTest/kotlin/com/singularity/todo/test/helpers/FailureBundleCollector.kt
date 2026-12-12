package com.singularity.todo.test.helpers

import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import org.koin.core.Koin

/**
 * The bundle collection of a failed attempt.
 *
 * The seam exists for the retry policy: a test has to be able to observe that
 * the collector was **not called at all** for a failure the policy excludes.
 * A file that did not appear proves less than a collector that never ran.
 */
@OptIn(ExperimentalTestApi::class)
fun interface FailureBundleCollector {
    /**
     * Collects the failure bundle of one attempt.
     *
     * @param dirs         The owner of the directories — it decides where this
     *                     attempt's artifacts live.
     * @param testInstance The live test instance, for the screenshot.
     * @param app          The Koin application of the test, for the database dump.
     * @param attempt      The attempt number (1-based).
     * @param kermitBuffer The log ring buffer of the test, if any.
     * @param steps        The step recorder of the test, if any.
     * @param highlightTag The tag of the last failed step, if any.
     */
    suspend fun collect(
        dirs: DiagnosticsDirs,
        testInstance: DesktopComposeUiTest,
        app: Koin,
        attempt: Int,
        kermitBuffer: RingBufferLogWriter?,
        steps: StepRecorder?,
        highlightTag: String?,
    ): FailureBundle

    @OptIn(ExperimentalTestApi::class)
    companion object {
        /** The real collector — [FailureBundle.capture]. */
        val Default: FailureBundleCollector =
            FailureBundleCollector { dirs, testInstance, app, attempt, kermitBuffer, steps, highlightTag ->
                FailureBundle.capture(dirs, testInstance, app, attempt, kermitBuffer, steps, highlightTag)
            }
    }
}
