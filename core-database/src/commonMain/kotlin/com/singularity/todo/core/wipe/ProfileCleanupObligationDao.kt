package com.singularity.todo.core.wipe

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query

/**
 * The journal of the work a profile wipe owes.
 *
 * The rows are written inside the transaction that deletes the profile, and read
 * back by the run that resumes the work — at the start of the application, or by
 * a retry. A row that is still here is work that has not been done yet.
 */
@Dao
interface ProfileCleanupObligationDao {
    /** Every obligation that is still owed, oldest first. */
    @Query("SELECT * FROM profile_cleanup_obligation ORDER BY created_at")
    suspend fun listAll(): List<ProfileCleanupObligationEntity>

    /**
     * Writes the obligation, replacing the row with the same identity.
     *
     * Replacing rather than inserting is what makes a repeated wipe of the same
     * profile idempotent: the second wipe writes the same obligation, not a second
     * one, and a retry finds the row that is already there.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: ProfileCleanupObligationEntity)

    /**
     * Removes the obligation that has been paid. Returns the number of rows removed.
     *
     * The delete is scoped to the profile the obligation is about: an id alone is
     * enough to find the row, but a scoped predicate is what keeps the write from
     * reaching across profiles — the same rule every other scoped write in the
     * schema follows.
     */
    @Query("DELETE FROM profile_cleanup_obligation WHERE id = :id AND scoped_user_id = :scopedUserId")
    suspend fun delete(
        id: String,
        scopedUserId: String,
    ): Int
}
