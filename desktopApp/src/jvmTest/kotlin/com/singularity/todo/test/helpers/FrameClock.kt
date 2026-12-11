package com.singularity.todo.test.helpers

import com.singularity.todo.core.error.runCatchingCancellable

/**
 * Restores the frame clock to [autoAdvance].
 *
 * The restore never advances the clock — the frame was photographed, not played.
 * A failure to restore is reported through [report] and never thrown: it must
 * not replace the throwable the attempt is already failing with.
 */
internal fun restoreFrameClock(
    autoAdvance: Boolean,
    restore: (Boolean) -> Unit,
    report: (Throwable) -> Unit,
) {
    runCatchingCancellable { restore(autoAdvance) }
        .onFailure { report(it) }
}

/**
 * Runs [block] and restores the frame clock to [autoAdvance] afterwards.
 *
 * The restore happens on every path — the failure path and the success path —
 * and a failure to restore is reported, never thrown: it must not replace the
 * throwable the attempt is already failing with.
 */
internal suspend inline fun <T> withRestoredFrameClock(
    autoAdvance: Boolean,
    noinline restore: (Boolean) -> Unit,
    noinline report: (Throwable) -> Unit,
    block: suspend () -> T,
): T =
    try {
        block()
    } finally {
        restoreFrameClock(autoAdvance, restore, report)
    }
