package com.singularity.todo.importer

/**
 * Runs the block and keeps its failure, the cancellation of the block included.
 *
 * `runCatching` would swallow a cancellation, and `runCatchingCancellable`
 * rethrows one — which is right for a caller that wants to stop, and wrong for a
 * publication that has to put its own state back before it stops. The
 * publication needs the cancellation as a value: the rollback runs for it too,
 * and the cancellation is rethrown afterwards, so nothing is swallowed and
 * nothing is left half done.
 *
 * The helper is not a suspend function on purpose: the block it runs is
 * inlined into the caller, so the block may suspend, and the failure it keeps
 * is the caller's to decide what to do with.
 */
@Suppress("TooGenericExceptionCaught")
internal inline fun <T> captureFailure(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (failure: Exception) {
        Result.failure(failure)
    }
