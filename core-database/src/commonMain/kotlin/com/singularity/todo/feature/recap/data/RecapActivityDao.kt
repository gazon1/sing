package com.singularity.todo.feature.recap.data

import androidx.room3.Dao
import androidx.room3.Query

/**
 * Reads what the user did inside a window.
 *
 * One query per fact, each of them scoped to the user: the recap is a statement
 * about one person's work, and a query that read another profile's rows would put
 * another person's week on this screen.
 */
@Dao
interface RecapActivityDao {
    /**
     * The tasks completed inside the window, newest first, with the name of the
     * project they belong to.
     *
     * The project is joined rather than read separately: the recap says which
     * project a task belonged to, and a task whose project was deleted keeps the
     * name it had — the join finds nothing for it, and the fact carries no project.
     */
    @Query(
        """
        SELECT t.title AS title, p.name AS projectName
        FROM tasks t
        LEFT JOIN projects p ON p.id = t.project_id AND p.deleted_at IS NULL
        WHERE t.user_id = :userId
          AND t.completed_at IS NOT NULL
          AND t.completed_at >= :startMs
          AND t.completed_at < :endMs
        ORDER BY t.completed_at DESC
        LIMIT :limit
        """,
    )
    suspend fun completedTasks(
        userId: String,
        startMs: Long,
        endMs: Long,
        limit: Int,
    ): List<CompletedTaskRow>

    /** How many tasks were completed inside the window. */
    @Query(
        """
        SELECT COUNT(*) FROM tasks
        WHERE user_id = :userId
          AND completed_at IS NOT NULL
          AND completed_at >= :startMs
          AND completed_at < :endMs
        """,
    )
    suspend fun completedCount(
        userId: String,
        startMs: Long,
        endMs: Long,
    ): Int

    /** How many notes were written inside the window. */
    @Query(
        """
        SELECT COUNT(*) FROM notes
        WHERE user_id = :userId
          AND created_at >= :startMs
          AND created_at < :endMs
          AND deleted_at IS NULL
        """,
    )
    suspend fun notesCreated(
        userId: String,
        startMs: Long,
        endMs: Long,
    ): Int

    /**
     * How many milliseconds were tracked inside the window.
     *
     * An entry that is still running is counted up to the end of the window, and
     * an entry that started before the window is counted from its start: the work
     * that happened inside the window is the work inside the window, whichever
     * side of the boundary the entry began on.
     */
    @Query(
        """
        SELECT COALESCE(SUM(
            MIN(COALESCE(ended_at, :endMs), :endMs) - MAX(started_at, :startMs)
        ), 0)
        FROM time_entries
        WHERE user_id = :userId
          AND started_at < :endMs
          AND COALESCE(ended_at, :endMs) > :startMs
          AND deleted_at IS NULL
        """,
    )
    suspend fun trackedMillis(
        userId: String,
        startMs: Long,
        endMs: Long,
    ): Long
}

/** One completed task, as the activity query returns it. */
data class CompletedTaskRow(val title: String, val projectName: String?)
