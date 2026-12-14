package com.singularity.todo.feature.agenda.presentation.viewmodel

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.ui.components.CountdownStateMachine
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * The undo offer the agenda holds open after a task leaves the list.
 *
 * The offer *is* the affordance: the screen's snackbar is driven by it and
 * dismissed when it clears. There is one offer at a time — the offer that was
 * made last is the one the user is looking at, and the one before it is gone.
 *
 * The window is the only clock. The snackbar is presented for as long as the
 * offer is here, and the offer is here for the length of the window: an
 * affordance that outlives the window offers an Undo that silently does
 * nothing, and one that dies early denies an undo the user was still entitled
 * to.
 *
 * @param scope the scope the window's countdown runs in.
 * @param windowMs how long the offer stays up, in milliseconds.
 */
@OptIn(ExperimentalAtomicApi::class)
class AgendaUndoWindow(private val scope: AutoCloseableCoroutineScope, private val windowMs: Long) {
    private val _pending = MutableStateFlow<PendingUndo?>(null)

    /** The offer, or null when there is none. */
    val pending: StateFlow<PendingUndo?> = _pending.asStateFlow()

    private val countdown =
        CountdownStateMachine(
            scope = scope,
            windowMs = windowMs,
            onExpired = { _pending.value = null },
        )

    /** The progress of the window, for the snackbar's progress bar. */
    val countdownProgress: StateFlow<Float?> = countdown.progress

    /**
     * Identity of the offer slot.
     *
     * The scope runs on `Dispatchers.Default` — a multi-threaded pool — so two
     * offers made in quick succession genuinely interleave, and the first one's
     * timer can still be live when the second claims the slot. Cancelling the
     * job is best-effort there; comparing generations is not.
     */
    private val slot = AtomicInt(0)

    /**
     * Makes the offer and opens the window.
     *
     * @param pending the offer.
     */
    fun offer(pending: PendingUndo) {
        val generation = slot.incrementAndFetch()
        _pending.value = pending
        countdown.start { slot.load() == generation }
    }

    /** The offer that is open right now, if there is one. */
    fun current(): PendingUndo? = _pending.value

    /**
     * Takes the offer down.
     *
     * Called when the reversal worked, and when the screen is leaving. It is
     * *not* called when a reversal failed: a failed reversal must leave the
     * offer addressable, because clearing it removes the only recovery path at
     * the exact moment the user needs it.
     */
    fun clear() {
        countdown.cancel()
        _pending.value = null
    }
}

/**
 * One or more tasks that have left the list and are pending an undo window.
 *
 * There are two ways a task leaves the list, and the undo reverses each of them
 * in its own way: a deleted task comes back as it was, and a closed task comes
 * back open.
 */
sealed interface PendingUndo {
    /** The tasks the offer is about (one for a single action, many for a bulk one). */
    val taskIds: List<TaskId>

    /** The short label the snackbar shows. */
    val label: String

    /**
     * The tasks were deleted: the undo takes them out of the trash.
     *
     * @param taskIds the deleted tasks.
     * @param label the label the snackbar shows.
     */
    data class Deleted(override val taskIds: List<TaskId>, override val label: String) : PendingUndo

    /**
     * The tasks were closed: the undo opens them again, and takes them out of
     * the trash when they were moved there.
     *
     * @param taskIds the closed tasks.
     * @param label the label the snackbar shows.
     * @param trashed whether the tasks were moved to the trash. A task that
     *   stayed in the list is only opened again — there is nothing to take out
     *   of the trash.
     */
    data class Completed(override val taskIds: List<TaskId>, override val label: String, val trashed: Boolean) :
        PendingUndo
}

/** The label of a bulk offer: how many tasks it is about. */
internal fun taskCountLabel(count: Int): String = "$count task${if (count != 1) "s" else ""}"
