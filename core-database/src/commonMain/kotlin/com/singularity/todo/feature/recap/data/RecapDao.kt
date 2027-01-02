package com.singularity.todo.feature.recap.data

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.PrimaryKey
import androidx.room3.Query
import kotlinx.coroutines.flow.Flow

/**
 * The recaps of a user — one row per period that has been recapped.
 *
 * The row is the record of a period that has closed, so it is written once and
 * not rewritten: a period that closed yesterday is a fact about yesterday, and
 * a task completed today does not belong to it.
 *
 * The unique index on `(user_id, period, period_start)` is what makes "one recap
 * per period" a fact of the database rather than a fact of the caller: two
 * generations of the same period race, and the second one loses.
 */
@Entity(
    tableName = "recaps",
    indices = [
        Index("user_id"),
        Index(value = ["user_id", "period", "period_start"], unique = true),
    ],
)
data class RecapEntity(
    @PrimaryKey val id: String,
    @ColumnInfo("user_id") val userId: String,
    /** The period, by its stable storage name. */
    @ColumnInfo("period") val period: String,
    /** The start of the period, epoch millis. */
    @ColumnInfo("period_start") val periodStart: Long,
    /** The end of the period, epoch millis — the start of the next one. */
    @ColumnInfo("period_end") val periodEnd: Long,
    /** When the recap was written, epoch millis. */
    @ColumnInfo("generated_at") val generatedAt: Long,
    @ColumnInfo("tasks_completed") val tasksCompleted: Int,
    @ColumnInfo("notes_created") val notesCreated: Int,
    @ColumnInfo("minutes_tracked") val minutesTracked: Int,
    /** The titles of the completed tasks, as a JSON array of strings. */
    @ColumnInfo("highlights") val highlights: String,
)

/**
 * Reads and writes the recaps of one user.
 *
 * Every read names its user: the recaps of one profile are not the recaps of
 * another, and a device with two profiles on it must not show one profile's
 * weeks to the other.
 */
@Dao
interface RecapDao {
    /** Every recap of the user, newest period first. */
    @Query("SELECT * FROM recaps WHERE user_id = :userId ORDER BY period_start DESC")
    fun watchAll(userId: String): Flow<List<RecapEntity>>

    /** The recap of one period, or null when the period has not been recapped. */
    @Query(
        """
        SELECT * FROM recaps
        WHERE user_id = :userId AND period = :period AND period_start = :periodStart
        LIMIT 1
        """,
    )
    suspend fun find(
        userId: String,
        period: String,
        periodStart: Long,
    ): RecapEntity?

    /**
     * Writes the recap of one period.
     *
     * The write is refused when the period already has one: the unique index
     * on `(user_id, period, period_start)` says so, and the refusal is the
     * index's own. A recap of a closed period is a record of that period, so
     * a write that comes second does not rewrite the one that came first.
     *
     * The refusal is a row that was not written rather than an error: two
     * generations of the same period race, and the second one is told that the
     * period has its recap instead of failing as if it had been a mistake.
     * Every other failure of the database is still a failure.
     *
     * @return the row id of the written recap, or `-1` when the period already
     *   had one and nothing was written.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: RecapEntity): Long

    /** Drops every recap of the user — used when a profile is erased. */
    @Query("DELETE FROM recaps WHERE user_id = :userId")
    suspend fun deleteAllForUser(userId: String): Int
}
