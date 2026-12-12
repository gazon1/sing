package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.coroutines.KeyedWriteQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred

/**
 * The draft writes the tasks feature owes — ordered by the moment they were asked
 * for, and outliving the entry that asked for them. Task Detail uses it for its
 * draft; Task Create uses it for the discard clear that must survive navigation.
 *
 * Backed by [KeyedWriteQueue]: the place in the queue is taken synchronously at request time,
 * so a delayed flush cannot land after a newer edit of the same target. Writes of different
 * targets do not block each other.
 *
 * ## The writer owns every write of the draft
 *
 * There is one way to write this draft, and it is here: the debounce that follows a
 * keystroke and the flush that a navigation or a disposal asks for both start their write
 * on the writer's scope. A write that rode the screen's scope would be cancelled by the
 * very disposal that asks for it (#3292) — and the disposal is one of the two callers.
 *
 * The writer hands back the outcome and keeps the ownership: a caller that awaits the
 * write is not its owner, and a caller that is cancelled while it waits does not cancel
 * the write.
 */
class TaskDetailDraftWriter(
    /** The scope the writes run on. It belongs to the writer, and it is never cancelled. */
    private val scope: CoroutineScope,
) {
    private val queue = KeyedWriteQueue(scope)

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
}
