package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.coroutines.KeyedWriteQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job

/**
 * The writes the task detail's draft owes the repository — ordered by the moment they
 * were asked for, and outliving the entry that asked for them.
 *
 * Backed by [KeyedWriteQueue]: the place in the queue is taken synchronously at request time,
 * so a delayed flush cannot land after a newer edit of the same target. Writes of different
 * targets do not block each other.
 */
class TaskDetailDraftWriter(
    /** The scope the flush writes on. It belongs to the writer, and it is never cancelled. */
    private val scope: CoroutineScope,
) {
    private val queue = KeyedWriteQueue(scope)

    /**
     * Starts [block] for [target] on the writer's own scope.
     *
     * This is the write the disposal asks for: it outlives the entry that asked for it.
     */
    fun launch(
        target: String,
        block: suspend () -> Unit,
    ): Job = queue.launch(target, block)

    /**
     * Starts [block] for [target] on the writer's own scope and returns its result.
     *
     * This is the write the navigation asks for: it outlives the entry that asked for
     * it, and the caller that waits for the outcome waits for the write and not for
     * the screen.
     */
    fun <T> async(
        target: String,
        block: suspend () -> T,
    ): Deferred<T> = queue.async(target, block)

    /**
     * Starts [block] for [target] on [owner]'s scope.
     *
     * This is the write the screen asks for: it belongs to the screen and is cancelled with it.
     * The place in the queue is taken now, so a write that dies does not let a newer one
     * overtake an older one.
     */
    fun launchOn(
        target: String,
        owner: CoroutineScope,
        block: suspend () -> Unit,
    ): Job = queue.launchOn(target, owner, block)
}
