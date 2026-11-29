package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The writes the task detail's draft owes the repository — ordered, and outliving
 * the entry that asked for them.
 *
 * ## Why the writes are ordered
 *
 * A detail's draft is written twice: by the debounce that follows a keystroke, and
 * by the flush that the entry's disposal asks for. The flush carries the value the
 * person typed; a detail that is opened again right afterwards carries a newer one.
 * When the two writes run at the same time, the older value can land last and undo
 * the newer edit — the title the person typed twice, with the first one winning.
 *
 * So every write for one target queues behind the write that was asked for before
 * it. The queue is per target: a task's title and a task's description are two
 * writes of the same row and must not race each other, but a write of another task
 * must not wait for them.
 *
 * ## Why the writer owns a scope
 *
 * The write the disposal asks for outlives the entry: the disposal clears the
 * entry's ViewModel, and the ViewModel's scope with it. A write on that scope would
 * be cancelled by the very disposal that asked for it (#3298) — the edit thrown away
 * by the pop that was supposed to keep it.
 *
 * This writer is a narrowly scoped singleton: the only long-lived thing the task
 * detail's draft knows about, bound in the tasks DI module next to the use cases it
 * drives.
 */
class TaskDetailDraftWriter(
    /** The scope the flush writes on. It belongs to the writer, and it is never cancelled. */
    private val scope: CoroutineScope,
) {
    /** One queue per write target — a task row, or a series. */
    private val queues = mutableMapOf<String, Mutex>()
    private val queuesGuard = Mutex()

    /**
     * Writes [block] for [target], after the writes for [target] that were asked for
     * before it.
     *
     * The caller's scope owns the call: a write that belongs to the screen is
     * cancelled with the screen, and a write that has to survive the screen is
     * started with [launch] instead.
     */
    suspend fun <T> write(
        target: String,
        block: suspend () -> T,
    ): T {
        val queue = queuesGuard.withLock { queues.getOrPut(target) { Mutex() } }
        return queue.withLock { block() }
    }

    /**
     * Starts [block] for [target] on the writer's own scope.
     *
     * This is the write the disposal asks for: it outlives the entry that asked for
     * it, and it lands whether or not the screen is still there.
     */
    fun launch(
        target: String,
        block: suspend () -> Unit,
    ) {
        scope.launch { write(target, block) }
    }
}
