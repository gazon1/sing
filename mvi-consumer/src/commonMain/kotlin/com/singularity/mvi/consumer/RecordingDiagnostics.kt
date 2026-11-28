package com.singularity.mvi.consumer

import com.singularity.todo.core.ui.MviDiagnostics
import com.singularity.todo.core.ui.MviFailure
import com.singularity.todo.core.ui.MviLogLevel

/**
 * The consumer's own diagnostics — the replacement for the library's optional
 * error-reporting callback.
 *
 * The library cannot know what a failure means in an application it does not belong
 * to, so it asks: what do you report, how do you group it, and what do you say about
 * it? This class answers with the consumer's own knowledge, and it keeps what it was
 * told so a test can assert on it.
 *
 * It replaces an application crash reporter with nothing: the consumer has no
 * telemetry of its own here, and the point of the seam is that a consumer *may* have
 * one. A real consumer would forward `report` to its own reporting service and
 * `log` to its own logger.
 */
class RecordingDiagnostics : MviDiagnostics {
    /** Every failure this consumer was asked to classify, in order. */
    val classified: MutableList<MviFailure> = mutableListOf()

    /** Every failure this consumer was asked to report, with its grouping key. */
    val reported: MutableList<Pair<Throwable, String>> = mutableListOf()

    /** Every diagnosis line the runtime wrote, with its level. */
    val lines: MutableList<Pair<MviLogLevel, String>> = mutableListOf()

    override fun classify(
        error: Throwable,
        errorLabel: String,
    ): MviFailure {
        // The consumer's own rule: the throwable's message when it has one, and the
        // call-site label otherwise. The library only supplies the label.
        val failure =
            MviFailure(
                reportable = error,
                issueKey = errorLabel,
                message = error.message?.takeIf { it.isNotBlank() } ?: errorLabel,
            )
        classified += failure
        return failure
    }

    override fun report(
        error: Throwable,
        issueKey: String,
    ) {
        reported += error to issueKey
    }

    override fun log(
        level: MviLogLevel,
        message: String,
    ) {
        lines += level to message
    }
}
