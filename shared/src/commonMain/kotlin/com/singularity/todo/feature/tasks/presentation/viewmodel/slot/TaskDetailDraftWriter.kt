package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The writes the task detail's draft owes the repository — ordered by the moment they
 * were asked for, and outliving the entry that asked for them.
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
 * ## Why the place in the queue is taken when the write is *asked for*
 *
 * The place cannot be taken when the write *runs*. The flush is started on the
 * writer's own scope, and a scope's coroutine begins when the dispatcher gets to
 * it — so a write asked for later, on another scope, can reach the repository
 * first. The older snapshot would then land last, and the newer edit would be
 * gone: the exact defect the ordering is there to prevent.
 *
 * So the place is taken synchronously, on the thread that asks for the write: the
 * write is linked to the write asked for before it, and it waits for that one to
 * finish. The link is what orders the writes; the wait is what keeps two writes of
 * one row from reading and writing it at the same time.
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
    /**
     * The write asked for last, per target — a task row, or a series.
     *
     * The map is held in a [MutableStateFlow] because the place in the queue has to be
     * taken *synchronously*: a flow's update is atomic and does not suspend, so two
     * writes asked for at the same moment cannot take the same place, and the order
     * they take their places in is the order they were asked for.
     */
    private val queues = MutableStateFlow<Map<String, CompletableDeferred<Unit>>>(emptyMap())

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
        val write = reserve(target)
        val job = scope.launch { write.perform { block() } }
        // A coroutine that never ran its body — cancelled before it started — has to
        // let the queue move on. Nothing else would.
        job.invokeOnCompletion { write.release() }
    }

    /**
     * Starts [block] for [target] on [owner]'s scope.
     *
     * This is the write the screen asks for: it belongs to the screen, and it is
     * cancelled with it. The place in the queue is taken now, all the same, so a
     * write that dies does not let a newer one overtake an older one.
     */
    fun launchOn(
        target: String,
        owner: CoroutineScope,
        block: suspend () -> Unit,
    ) {
        val write = reserve(target)
        val job = owner.launch { write.perform { block() } }
        job.invokeOnCompletion { write.release() }
    }

    /**
     * Takes [target]'s next place in the queue — now, on the caller's thread.
     *
     * The place is a link: the write waits for the write asked for before it, and
     * the write asked for after it waits for this one.
     */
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

    /**
     * One write's place in one target's queue.
     *
     * The write waits for [previous] — the write asked for before it — and lets the
     * next one go when it is done.
     */
    private inner class Write(
        private val target: String,
        private val previous: CompletableDeferred<Unit>,
        private val own: CompletableDeferred<Unit>,
    ) {
        /** Runs [block] after the write asked for before this one has finished. */
        suspend fun <T> perform(block: suspend () -> T): T =
            try {
                previous.await()
                block()
            } finally {
                release()
            }

        /**
         * Lets the next write of this target go, and forgets the target when this was
         * the last write waiting for it.
         *
         * The place is given up only after the write asked for before this one has
         * finished. A write that dies — cancelled with its screen, or failed at the
         * repository — writes nothing, so it is tempting to let the next write past it
         * right away. But the write before it may still be running, and the next write
         * would then land *before* it: the older value would arrive last and undo the
         * newer edit, which is the defect the queue is there to prevent.
         *
         * So a dead write keeps its place until the write before it is done. The queue
         * still moves — nothing waits for the dead write's own body, only for the one
         * before it — and the order the writes were asked for is kept.
         *
         * The target is forgotten only when nothing else is waiting: a write that is
         * still queued holds the place, and dropping it would let a new write start
         * beside that one.
         */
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
