package com.singularity.todo.feature.reminders.domain.port

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.flow.Flow

/**
 * Repository port for [Reminder] persistence.
 * Platform implementations: Room (Android/desktop) via [ReminderDao].
 */
interface ReminderRepository {
    // ─── Generic CRUD (ambient user) ─────────────────────────────────────────

    /** All reminders for the current user. */
    fun observeAll(): Flow<List<Reminder>>

    /**
     * Every reminder, across every profile.
     *
     * ## Why a repository scoped to one profile can offer this
     *
     * Arming OS alarms is a device-wide operation. A phone that reboots must re-arm every
     * reminder it holds, not only the ones belonging to whichever profile happened to be
     * active when it came back — otherwise a reminder for a second profile silently never
     * fires until its owner switches to it and relaunches.
     *
     * Reads only, and the single sanctioned hole in profile isolation for this table.
     * See `CrossProfileReadRegistry`.
     */
    fun observeAllProfiles(): Flow<List<Reminder>>

    /** Single reminder observation by [id] for the current user. */
    fun observe(id: ReminderId): Flow<Reminder?>

    /** Get a reminder by [id] for the current user. */
    suspend fun get(id: ReminderId): Reminder?

    /**
     * Get a reminder by [id] for an explicit owner, whichever profile is active.
     *
     * The scoped [get] answers for the *active* profile, which is the wrong answer for
     * a caller that knows whose reminder it is asking about: a delivery that fires a
     * reminder for a profile that is not active would be told the row does not exist, and
     * a reconciliation that re-reads the row it was moving would read a different
     * profile's answer (or none) and conclude the row was deleted.
     *
     * Scoped by owner, not open: the row is still one profile's, and the id alone never
     * crosses a profile boundary.
     */
    suspend fun get(
        id: ReminderId,
        userId: UserId,
    ): Reminder?

    /** Creates or updates a reminder. Returns the saved reminder. */
    suspend fun upsert(reminder: Reminder): Result<Unit>

    /**
     * Deletes a reminder by [id] for an explicit [userId].
     *
     * The owner is part of the key rather than an ambient assumption: a caller that
     * knows whose reminder it is deleting must not delete another profile's row, and a
     * caller that only knows the id can pass the owner it read the row with.
     */
    suspend fun delete(
        id: ReminderId,
        userId: UserId,
    ): Result<Unit>

    // ─── Domain methods ───────────────────────────────────────────────────────

    /** IDs of tasks that have at least one recurring reminder. */
    fun observeRecurringTaskIds(): Flow<Set<TaskId>>

    /** Reminders for a specific task. */
    fun watchByTask(taskId: TaskId): Flow<List<Reminder>>

    /** Reminders due before [nowEpochMs] for the current user. */
    fun watchDueBefore(nowEpochMs: Long): Flow<List<Reminder>>

    /**
     * Most-recent [limit] reminders due before [nowEpochMs] for the current user.
     * Used by [AlarmReceiver] to catch up past-due reminders on boot without loading all rows.
     */
    fun watchRecentDueBefore(
        nowEpochMs: Long,
        limit: Int,
    ): Flow<List<Reminder>>

    /** Deletes all reminders for a task. */
    suspend fun deleteByTask(taskId: TaskId): Result<Unit>

    /**
     * Records that a reminder was successfully fired at [lastFiredAt].
     * Used by [ReminderScheduler] to prevent re-firing a recurring reminder too soon.
     */
    suspend fun markFired(
        reminderId: ReminderId,
        lastFiredAt: Long,
    ): Result<Unit>
}
