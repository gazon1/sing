package com.singularity.todo.core.coroutines

import kotlinx.coroutines.Deferred

/**
 * The record of the last write of one target: the values it was asked for, the edit it
 * was made for, and how it ended.
 *
 * ## Why the record is shared
 *
 * Two screens write a draft — the task detail and the project detail — and both need the
 * same answers about the write that was started last: is it still on its way, did it
 * land, was it refused, and is it the write of these values at all. Each of them kept
 * its own record and its own copy of the decision. The [KeyedWriteQueue] orders the
 * writes; this record says which of them is the write the screen is waiting for.
 *
 * ## Why the edit is part of the identity
 *
 * A write is identified by the values it carries *and* the edit it carries them for.
 * The same text typed again is a new edit and a new write: a write that was refused is
 * not tried again behind the person's back, while the edit that followed it is written.
 * Without the count of the edits, a person who types the same words again after a
 * refusal would be taken for the person who already tried them.
 *
 * ## Why the values are the ones the write was asked for
 *
 * The record holds the values the write was *asked* for, not the ones it happened to
 * write. A write that reads the draft when it runs writes the draft as it stands then,
 * and the record still says what it was asked for — so the question "is the last write
 * the write of the draft as it is now?" is answered conservatively: a write that was
 * asked for older values is not taken for the write of the draft as it is now.
 *
 * ## What the record does not do
 *
 * It does not order the writes — the [KeyedWriteQueue] does — and it does not own the
 * write: the write belongs to the queue's scope and outlives the screen that asked for
 * it. Awaiting the write is the caller's business, and cancelling the awaiter does not
 * cancel the write.
 */
class LatestWrite<V>(
    /** The values the write was asked for. */
    val values: V,
    /** The edit the write was made for. */
    val edit: Long,
    /** The write itself. */
    val write: Deferred<Result<Unit>>,
) {
    /** Whether the write is still on its way. */
    val isRunning: Boolean get() = !write.isCompleted

    /** Whether the write landed. */
    val isLanded: Boolean get() = write.isCompleted && outcome()?.isSuccess == true

    /** Whether the write was refused — it ended, and it did not land. */
    val isRefused: Boolean get() = write.isCompleted && !isLanded

    /**
     * Whether this write is the write of [values] of [edit].
     *
     * The values alone do not tell one write from another: the same text typed again is
     * a new edit, and that edit is a new write.
     */
    fun isWriteOf(
        values: V,
        edit: Long,
    ): Boolean = this.values == values && this.edit == edit

    /**
     * The outcome of the write, or `null` while it is still on its way.
     *
     * A write that died instead of landing has no outcome to report: it is a refusal,
     * not a success, and the caller hears about it through the failure it carries.
     */
    private fun outcome(): Result<Unit>? =
        if (!write.isCompleted) {
            null
        } else {
            runCatching { write.getCompleted() }.getOrNull()
        }
}
