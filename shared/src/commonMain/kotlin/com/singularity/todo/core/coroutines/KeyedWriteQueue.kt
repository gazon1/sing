package com.singularity.todo.core.coroutines

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Orders writes by the moment they were asked for, per target, on scopes that outlive the
 * screen that asked for them.
 *
 * ## Why the place is taken when the write is *asked for*
 *
 * A write started on a background scope begins when the dispatcher gets to it, so a write
 * asked for later can reach the repository first. Taking the place synchronously, on the
 * caller's thread, makes the request order the execution order.
 *
 * ## Why the queue is per target
 *
 * Writes of the same entity must not race each other; writes of different entities must not
 * wait for each other.
 *
 * ## Cancellation
 *
 * A write that dies before it runs, fails, or is cancelled does not hold the queue. It keeps
 * its place until the write before it finishes, so a newer write cannot overtake a still-running
 * older one.
 */
class KeyedWriteQueue(
    /** The scope writes launched by [launch]/[async] run on. It is never cancelled by callers. */
    private val scope: CoroutineScope,
) {
    private val queues = MutableStateFlow<Map<String, CompletableDeferred<Unit>>>(emptyMap())

    /** The targets that currently have a reserved or running write. For tests/diagnostics. */
    internal val activeTargets: Set<String>
        get() = queues.value.keys

    /**
     * Starts [block] for [target] on the writer's own scope.
     *
     * The write outlives the caller; awaiting the returned [Job] from a cancelled caller does
     * not cancel the write.
     */
    fun launch(
        target: String,
        block: suspend () -> Unit,
    ): Job {
        val write = reserve(target)
        val job = scope.launch { write.perform { block() } }
        job.invokeOnCompletion { write.release() }
        return job
    }

    /**
     * Starts [block] for [target] on [owner]'s scope.
     *
     * The place in the queue is taken now, so a write that dies does not let a newer one
     * overtake an older one. The write itself is cancelled with [owner].
     */
    fun launchOn(
        target: String,
        owner: CoroutineScope,
        block: suspend () -> Unit,
    ): Job {
        val write = reserve(target)
        val job = owner.launch { write.perform { block() } }
        job.invokeOnCompletion { write.release() }
        return job
    }

    /**
     * Starts [block] for [target] on the writer's own scope and returns its result.
     *
     * The write outlives the caller. Awaiting the returned [Deferred] does not make the caller
     * an owner of the write: cancelling the awaiter does not cancel the write.
     */
    fun <T> async(
        target: String,
        block: suspend () -> T,
    ): Deferred<T> {
        val write = reserve(target)
        val deferred = scope.async { write.perform { block() } }
        deferred.invokeOnCompletion { write.release() }
        return deferred
    }

    /**
     * Starts [block] for [target] on [owner]'s scope and returns its result.
     *
     * The place in the queue is taken now. The write itself is cancelled with [owner].
     */
    fun <T> asyncOn(
        target: String,
        owner: CoroutineScope,
        block: suspend () -> T,
    ): Deferred<T> {
        val write = reserve(target)
        val deferred = owner.async { write.perform { block() } }
        deferred.invokeOnCompletion { write.release() }
        return deferred
    }

    private fun reserve(target: String): Write {
        var reserved: Write? = null
        queues.update { current ->
            val previous = current[target] ?: CompletableDeferred(Unit)
            val own = CompletableDeferred<Unit>()
            reserved = Write(target, previous, own)
            current + (target to own)
        }
        return checkNotNull(reserved) { "the reservation has to happen" }
    }

    private inner class Write(
        private val target: String,
        private val previous: CompletableDeferred<Unit>,
        private val own: CompletableDeferred<Unit>,
    ) {
        suspend fun <T> perform(block: suspend () -> T): T =
            try {
                previous.await()
                block()
            } finally {
                release()
            }

        fun release() {
            previous.invokeOnCompletion {
                own.complete(Unit)
                queues.update { current ->
                    if (current[target] === own) current - target else current
                }
            }
        }
    }
}
