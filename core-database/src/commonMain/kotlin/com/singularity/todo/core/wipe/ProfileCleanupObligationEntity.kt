package com.singularity.todo.core.wipe

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.PrimaryKey

/**
 * A piece of work that a profile wipe owes and that lives outside the database.
 *
 * ## Why this is a row and not a post-commit callback
 *
 * A wipe deletes two kinds of things: the rows of the profile, and the work that
 * waits for those rows to be gone — the attachment files, the editor drafts. The
 * rows are undone by a rollback; the work is not. It can only run after the commit,
 * and a process that dies between the commit and the work leaves it undone with
 * nothing left to say so.
 *
 * The attachment files have a journal of their own — the cleanup table, keyed by
 * the path that is still owed. The drafts had none: the clear was a callback held
 * in memory, and a process that died took the callback with it. So the drafts of a
 * deleted profile stayed in the store forever, and no run could tell that they
 * were owed.
 *
 * This row is that missing journal: the obligation is written in the same
 * transaction as the delete, so a rollback leaves no obligation and a commit
 * cannot lose one. A row that is still here after the work has run is the
 * obligation that has not been paid yet.
 *
 * @property id the identity of the operation. It is derived from what the work
 *   is about — the kind and the profile it belongs to — so a repeated wipe of the
 *   same profile writes the same row instead of a second one, and a retry after a
 *   crash finds the obligation it is supposed to finish.
 * @property kind what the obligation is about; see [KIND_DRAFTS].
 * @property scopedUserId whose drafts the obligation clears, in the profile-scoped
 *   form the draft store keys by.
 * @property state where the obligation stands; see [STATE_PENDING].
 * @property createdAt when the obligation was written, in epoch milliseconds.
 */
@Entity(tableName = "profile_cleanup_obligation")
data class ProfileCleanupObligationEntity(
    @PrimaryKey val id: String,
    val kind: String,
    @ColumnInfo("scoped_user_id") val scopedUserId: String,
    val state: String,
    @ColumnInfo("created_at") val createdAt: Long,
) {
    companion object {
        /** The obligation clears the editor drafts of a profile. */
        const val KIND_DRAFTS: String = "drafts"

        /** The obligation is written and not yet paid. */
        const val STATE_PENDING: String = "pending"

        /**
         * The identity of the drafts obligation of a profile-scoped id.
         *
         * Derived rather than random: a wipe that runs twice for the same profile
         * must not leave two obligations behind, and a retry after a crash must
         * find the row that is already there.
         */
        fun draftsObligationId(scopedUserId: String): String = "$KIND_DRAFTS:$scopedUserId"
    }
}
