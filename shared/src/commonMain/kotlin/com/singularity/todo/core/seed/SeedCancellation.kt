package com.singularity.todo.core.seed

import kotlinx.coroutines.CancellationException

/**
 * Runs [block], and hands a cancellation to [onCancellation] before it goes on
 * its way.
 *
 * ## Why the seed needs this
 *
 * A cancellation is a failure of the seed like any other: it stopped the write,
 * and the take-back that follows has to be able to say what happened to it. So
 * the cancellation is caught here, kept, and thrown on - the caller still sees
 * the very exception the cancellation carries, and the take-back can add its
 * own failures to it instead of losing them.
 *
 * The catch is not in a suspend function on purpose: the rule that keeps a
 * cancellation from being swallowed wants the catch to rethrow first, and a
 * catch that first *keeps* the cancellation is not a swallow - the exception
 * leaves this function exactly as it came in.
 *
 * @param onCancellation what to do with the cancellation that stopped the
 *   block - the seed keeps it, so the take-back can add its failures to it.
 * @param block the work; it may call suspend functions, the block is inlined.
 */
internal inline fun <T> capturingCancellation(
    onCancellation: (CancellationException) -> Unit,
    block: () -> T,
): T =
    try {
        block()
    } catch (cancellation: CancellationException) {
        onCancellation(cancellation)
        throw cancellation
    }
