package com.singularity.todo.core.database

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import com.singularity.todo.core.sync.SyncLifetimeQueries
import com.singularity.todo.core.sync.SyncScope
import com.singularity.todo.feature.notes.KnowledgeArticle
import kotlinx.coroutines.flow.Flow

// LargeClass is suppressed: the finding is inherited, not introduced here —
// TaskDao has been one Room DAO by design for longer than this branch, and
// :core-database:detekt already fails on it on main (it is not in the
// baseline, and the baseline may only shrink). Splitting the DAO into several
// interfaces is a change of its own — see
// docs/reviews/3195-blocking-tasks-read-review.md, which recorded the same
// inherited failure.
@Suppress("LargeClass")
@Dao
interface TaskDao :
    TaskOverviewQueries,
    TaskSingleTaskQueries,
    TaskSeriesQueries,
    TaskSubtaskQueries,
    TaskFilterQueries,
    TaskWriteCommands,
    TaskBlockingQueries,
    TaskTagLinkQueries,
    TaskDependencyQueries,
    TaskOutgoingLinkQueries,
    TaskLifecycleQueries,
    TaskCrossRefObservations

/**
 * Task list reads: the active list, the trash, the someday bucket and the date and project projections.
 */
interface TaskOverviewQueries {
    @Query("SELECT * FROM tasks WHERE user_id = :userId AND archived_at IS NULL ORDER BY due_date ASC, is_pinned DESC")
    fun watchActive(userId: String): Flow<List<TaskEntity>>

    @Query("SELECT * FROM tasks WHERE user_id = :userId AND archived_at IS NOT NULL ORDER BY archived_at DESC")
    fun watchTrash(userId: String): Flow<List<TaskEntity>>

    /**
     * Suspend counterpart of [watchTrash], for one-shot reads such as computing
     * which rows a bulk archive just changed (so they can be pushed to sync).
     */
    @Query("SELECT * FROM tasks WHERE user_id = :userId AND archived_at IS NOT NULL ORDER BY archived_at DESC")
    suspend fun getTrashForUser(userId: String): List<TaskEntity>

    @Query(
        "SELECT * FROM tasks WHERE user_id = :userId AND archived_at IS NULL AND someday = 1 ORDER BY created_at DESC",
    )
    fun watchSomeday(userId: String): Flow<List<TaskEntity>>

    /**
     * The live tasks that are not deferred — the query behind
     * [com.singularity.todo.feature.tasks.domain.model.TaskFilter.NotDeferred].
     *
     * [watchActive] is *wider* than this: it returns the deferred tasks too, so it
     * answers "everything that is not in the trash", which is what
     * [com.singularity.todo.feature.tasks.domain.model.TaskFilter.All] means. The two
     * names answer two questions, so the two reads are two queries — a filter whose
     * name says "not deferred" must not be served by a query that returns them.
     *
     * Completion is not part of this rule: a finished task that is not archived is
     * still here, because completing a task marks it and only archiving takes it away.
     */
    @Query(
        "SELECT * FROM tasks WHERE user_id = :userId AND archived_at IS NULL AND someday = 0 ORDER BY due_date ASC, is_pinned DESC",
    )
    fun watchNotDeferred(userId: String): Flow<List<TaskEntity>>

    @Query(
        "SELECT * FROM tasks WHERE user_id = :userId AND archived_at IS NULL AND due_date = :date ORDER BY is_pinned DESC, due_time ASC",
    )
    fun watchByDate(
        userId: String,
        date: String,
    ): Flow<List<TaskEntity>>

    @Query(
        "SELECT * FROM tasks WHERE user_id = :userId AND archived_at IS NULL AND due_date > :today AND due_date <= :endDate ORDER BY due_date ASC, is_pinned DESC",
    )
    fun watchUpcoming(
        userId: String,
        today: String,
        endDate: String,
    ): Flow<List<TaskEntity>>

    @Query(
        "SELECT * FROM tasks WHERE user_id = :userId AND archived_at IS NULL AND project_id = :projectId ORDER BY is_pinned DESC, due_date ASC",
    )
    fun watchByProject(
        userId: String,
        projectId: String,
    ): Flow<List<TaskEntity>>

    @Query(
        "SELECT * FROM tasks WHERE user_id = :userId AND archived_at IS NULL AND due_date >= :from AND due_date <= :to ORDER BY due_date ASC, is_pinned DESC",
    )
    fun watchByDateRange(
        userId: String,
        from: String,
        to: String,
    ): Flow<List<TaskEntity>>
}

/**
 * Single-task reads by id, each next to its owner-scoped counterpart.
 */
interface TaskSingleTaskQueries {
    @Query("SELECT * FROM tasks WHERE id = :id")
    fun watchById(id: String): Flow<TaskEntity?>

    /**
     * Scoped read. [watchById] / [getById] filter by id alone, so a repository
     * using them can return another user's task; these are the user-scoped
     * counterparts every repository read path should use.
     */
    @Query("SELECT * FROM tasks WHERE id = :id AND user_id = :userId")
    fun watchByIdForUser(
        id: String,
        userId: String,
    ): Flow<TaskEntity?>

    @Query("SELECT * FROM tasks WHERE id = :id")
    suspend fun getById(id: String): TaskEntity?

    /** Scoped counterpart of [getById] — see [watchByIdForUser]. */
    @Query("SELECT * FROM tasks WHERE id = :id AND user_id = :userId")
    suspend fun getByIdForUser(
        id: String,
        userId: String,
    ): TaskEntity?
}

/**
 * Recurring-series reads.
 */
interface TaskSeriesQueries {
    /**
     * The rows of one series, in date order.
     *
     * Scoped by user as well as by series: the id travels in the sync payload, so
     * a row that arrived from another profile has to stay invisible here.
     */
    @Query("SELECT * FROM tasks WHERE series_id = :seriesId AND user_id = :userId ORDER BY due_date ASC")
    fun observeSeriesForUser(
        seriesId: String,
        userId: String,
    ): Flow<List<TaskEntity>>

    /**
     * The rows of one series, in date order — read once, not watched.
     *
     * The write path needs this: a row that is written is the row that says what
     * the work is, and the other rows of the series are realigned to it.
     */
    @Query("SELECT * FROM tasks WHERE series_id = :seriesId AND user_id = :userId ORDER BY due_date ASC")
    suspend fun getSeriesForUser(
        seriesId: String,
        userId: String,
    ): List<TaskEntity>

    /**
     * The active profile's legacy repeating rows: a rule but no series.
     *
     * The launch repair adopts these into series. The condition — a rule and no
     * `series_id` — is exactly the shape the old one-row model left behind, and it
     * is a new statement on an existing table: `recurrence_rule` is indexed, and
     * nothing about the schema changes.
     *
     * Trashed rows are included: a legacy repeating task that was trashed before
     * the repair ran still carries a rule and no series id, and leaving it
     * unadopted means a restore would resurrect a rule without a series. The
     * repair adopts the row (stamping the series id) but does not materialise its
     * window — trashed work stays trashed.
     */
    @Query(
        "SELECT * FROM tasks WHERE user_id = :userId " +
            "AND recurrence_rule IS NOT NULL AND series_id IS NULL ORDER BY due_date ASC",
    )
    suspend fun legacyRecurringForUser(userId: String): List<TaskEntity>
}

/**
 * Subtask reads and the subtask reorder write.
 */
interface TaskSubtaskQueries {
    /**
     * Direct children of [parentId], in the order the user gave them.
     *
     * `sort_order` is the persisted position; `created_at` breaks ties for rows
     * that predate the reorder column or were created with the same order.
     */
    @Query(
        """
        SELECT * FROM tasks
        WHERE parent_task_id = :parentId AND user_id = :userId AND archived_at IS NULL
        ORDER BY sort_order ASC, created_at ASC
        """,
    )
    fun watchSubtasksForUser(
        parentId: String,
        userId: String,
    ): Flow<List<TaskEntity>>

    @Query(
        """
        SELECT id FROM tasks
        WHERE parent_task_id = :parentId AND user_id = :userId AND archived_at IS NULL
        """,
    )
    suspend fun listSubtaskIdsForUser(
        parentId: String,
        userId: String,
    ): List<String>

    @Query(
        """
        SELECT MAX(sort_order) FROM tasks
        WHERE parent_task_id = :parentId AND user_id = :userId AND archived_at IS NULL
        """,
    )
    suspend fun maxSubtaskSortOrderForUser(
        parentId: String,
        userId: String,
    ): Int?

    @Transaction
    suspend fun reorderSubtasksForUser(
        parentId: String,
        orderedIds: List<String>,
        updatedAt: Long,
        userId: String,
    ) {
        val currentIds = listSubtaskIdsForUser(parentId, userId).toSet()
        require(orderedIds.size == currentIds.size && orderedIds.toSet() == currentIds) {
            "Reorder must include the full current subtask set for parent $parentId"
        }
        orderedIds.forEachIndexed { index, id ->
            updateSubtaskSortOrderForUser(
                taskId = id,
                parentId = parentId,
                sortOrder = index,
                updatedAt = updatedAt,
                userId = userId,
            )
        }
    }

    @Query(
        """
        UPDATE tasks
        SET sort_order = :sortOrder, updated_at = :updatedAt
        WHERE id = :taskId
          AND parent_task_id = :parentId
          AND user_id = :userId
        """,
    )
    suspend fun updateSubtaskSortOrderForUser(
        taskId: String,
        parentId: String,
        sortOrder: Int,
        updatedAt: Long,
        userId: String,
    ): Int
}

/**
 * Filtered task reads: tags, priorities, a regular expression and the pinned flag.
 */
interface TaskFilterQueries {
    /**
     * Returns tasks that carry [tagId] either directly or via any tag group
     * inherited by their project.
     *
     * - direct: `task_tags` contains `(task_id, tag_id)`
     * - inherited: the task's `project_id` is in `project_tag_groups`,
     *   and the group contains a tag with `tags.id = tagId`
     *
     * Tags without a `group_id` are never inherited (they belong to no group).
     */
    @Query(
        """
        SELECT DISTINCT t.* FROM tasks t
        WHERE t.user_id = :userId
          AND t.archived_at IS NULL
          AND (
            EXISTS (SELECT 1 FROM task_tags WHERE task_id = t.id AND tag_id = :tagId)
            OR (
              t.project_id IS NOT NULL
              AND EXISTS (
                SELECT 1 FROM project_tag_groups ptg
                JOIN tags tg ON tg.group_id = ptg.tag_group_id
                WHERE ptg.project_id = t.project_id AND tg.id = :tagId
              )
            )
          )
        ORDER BY t.due_date ASC, t.is_pinned DESC
        """,
    )
    fun watchByTag(
        userId: String,
        tagId: String,
    ): Flow<List<TaskEntity>>

    /**
     * Returns tasks tagged with **any** of the given [tagIds], where "tagged"
     * includes both direct assignment and inheritance via the task's project.
     *
     * Uses Room's `IN (:list)` binding — pass `List<String>`, not `Set`.
     */
    @Query(
        """
        SELECT DISTINCT t.* FROM tasks t
        WHERE t.user_id = :userId
          AND t.archived_at IS NULL
          AND (
            EXISTS (SELECT 1 FROM task_tags WHERE task_id = t.id AND tag_id IN (:tagIds))
            OR (
              t.project_id IS NOT NULL
              AND EXISTS (
                SELECT 1 FROM project_tag_groups ptg
                JOIN tags tg ON tg.group_id = ptg.tag_group_id
                WHERE ptg.project_id = t.project_id AND tg.id IN (:tagIds)
              )
            )
          )
        ORDER BY t.due_date ASC, t.is_pinned DESC
        """,
    )
    fun watchByAnyTag(
        userId: String,
        tagIds: List<String>,
    ): Flow<List<TaskEntity>>

    /**
     * Returns tasks that carry **all** of the given [tagIds], where "carries"
     * means either directly tagged or inherited via the task's project.
     *
     * Semantics: for each filter tag there must exist at least one inherited
     * group OR a direct assignment. A task with tags `{t1,t2}` that is in a
     * project inheriting `{t2,t3}` matches `matchAll({t1,t3})` because t1 is
     * direct and t3 is covered by the inherited group.
     *
     * Uses Room's `IN (:list)` binding — pass `List<String>`, not `Set`.
     */
    @Query(
        """
        SELECT t.* FROM tasks t
        WHERE t.user_id = :userId
          AND t.archived_at IS NULL
          AND (
            SELECT COUNT(*) FROM (
              SELECT tag_id FROM task_tags WHERE task_id = t.id AND tag_id IN (:tagIds)
              UNION
              SELECT tg.id FROM project_tag_groups ptg
              JOIN tags tg ON tg.group_id = ptg.tag_group_id
              WHERE ptg.project_id = t.project_id AND tg.id IN (:tagIds)
            )
          ) = :size
        ORDER BY t.due_date ASC, t.is_pinned DESC
        """,
    )
    fun watchByAllTags(
        userId: String,
        tagIds: List<String>,
        size: Int,
    ): Flow<List<TaskEntity>>

    /**
     * Returns tasks whose priority is in the given [priorities] set.
     * Uses Room's `IN (:list)` binding — pass `List<String>`, not `Set`.
     */
    @Query(
        "SELECT * FROM tasks WHERE user_id = :userId AND archived_at IS NULL AND priority IN (:priorities) ORDER BY due_date ASC, is_pinned DESC",
    )
    fun watchByPriorities(
        userId: String,
        priorities: List<String>,
    ): Flow<List<TaskEntity>>

    /**
     * Returns tasks whose title contains [pattern] (case-insensitive substring match).
     * Uses SQLite `LIKE` with `'%' || :pattern || '%'` — no regular expression needed.
     * [pattern] is passed as a raw string and bound via Room's parameter binding.
     */
    @Query(
        "SELECT * FROM tasks WHERE user_id = :userId AND archived_at IS NULL AND lower(title) LIKE lower('%' || :pattern || '%') ORDER BY due_date ASC, is_pinned DESC",
    )
    fun watchByRegexp(
        userId: String,
        pattern: String,
    ): Flow<List<TaskEntity>>

    @Query(
        "SELECT * FROM tasks WHERE user_id = :userId AND archived_at IS NULL AND is_pinned = 1 ORDER BY is_pinned DESC, due_date ASC",
    )
    fun watchPinned(userId: String): Flow<List<TaskEntity>>

    @Query("UPDATE tasks SET is_pinned = :pinned, updated_at = :ts WHERE id = :id AND user_id = :userId")
    suspend fun setPinnedForUser(
        id: String,
        pinned: Boolean,
        ts: Long,
        userId: String,
    ): Int
}

/**
 * Ownership-scoped task writes.
 */
interface TaskWriteCommands {
    @Upsert
    suspend fun upsert(task: TaskEntity)

    // ── Ownership-scoped mutations ────────────────────────────────────────────
    //
    // Every mutation below takes a `userId` and returns the affected row count.
    // That `Int` is the enforcement signal: `0` means "no such row for this user"
    // and callers must treat the write as failed. This is the layer that cannot
    // be bypassed — `assertCanWrite` only covers methods that carry an entity,
    // and id-only methods have no userId to check.
    //
    // See docs/decisions/2026-09-27-write-layer-soundness.md.

    @Query("UPDATE tasks SET archived_at = :ts, updated_at = :ts WHERE id = :id AND user_id = :userId")
    suspend fun softDeleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int

    /**
     * Restores a soft-deleted task by clearing archivedAt. Returns row count.
     *
     * The task has to be archived to be restored: a task that is not in the trash
     * is not something a restore puts back, and a write that claimed to restore it
     * would say the trash was emptied when it was not.
     */
    @Query(
        "UPDATE tasks SET archived_at = NULL, updated_at = :ts " +
            "WHERE id = :id AND user_id = :userId AND archived_at IS NOT NULL",
    )
    suspend fun restoreForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int

    @Query("UPDATE tasks SET completed_at = :ts, updated_at = :ts WHERE id = :id AND user_id = :userId")
    suspend fun markCompleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int

    @Query("UPDATE tasks SET completed_at = NULL, updated_at = :ts WHERE id = :id AND user_id = :userId")
    suspend fun markIncompleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int

    /**
     * Completes the task **unless** one of its prerequisites is still open.
     *
     * The condition lives in the statement rather than in a check that runs
     * before it. A check-then-write is two statements with a window between
     * them, and the window is where another device closes the prerequisite: the
     * check said yes, the write said yes, and the task was closed while the
     * work it was waiting for had just been reopened. Here the statement
     * refuses, so the answer and the write are the same fact.
     *
     * Only the edges that block are considered — the ones with [verb]. The
     * others describe a relationship ("follows up on", "duplicates") that does
     * not make a task wait for anything.
     *
     * @return the number of rows written: `0` means the completion was refused
     *   because a prerequisite is still open, and `1` means it landed.
     */
    @Query(
        """
        UPDATE tasks SET completed_at = :ts, updated_at = :ts
        WHERE id = :id AND user_id = :userId
          AND NOT EXISTS (
            SELECT 1 FROM task_dependencies d
            JOIN tasks b ON b.id = d.depends_on_task_id AND b.user_id = :userId
            WHERE d.task_id = :id AND d.verb = :verb
              AND b.completed_at IS NULL AND b.archived_at IS NULL
          )
        """,
    )
    suspend fun markCompleteIfNotBlockedForUser(
        id: String,
        ts: Long,
        userId: String,
        verb: String,
    ): Int

    /**
     * Moves a task to its next due date, leaving every other field alone.
     *
     * The roll-forward of a recurring task changes the due date and nothing
     * else, so it is a narrow write. A full-row update would carry the row as
     * it was read back over a change another device made in the meantime — and
     * the completion it would carry along is the very thing the guard has to
     * refuse.
     *
     * @return the number of rows written: `0` means there was no such task.
     */
    @Query(
        "UPDATE tasks SET due_date = :dueDate, updated_at = :updatedAt " +
            "WHERE id = :id AND user_id = :userId",
    )
    suspend fun setDueDateForUser(
        id: String,
        dueDate: String?,
        updatedAt: Long,
        userId: String,
    ): Int
}

/**
 * Reads of the blocking relations between tasks.
 */
interface TaskBlockingQueries {
    /**
     * The ids among [taskIds] that have an open blocking prerequisite.
     *
     * A targeted read: it resolves the edges of the given tasks only, instead of
     * loading the whole task list and walking it. The answer is the same, the
     * cost is not — a project with a thousand tasks asks about ten of them.
     *
     * @param taskIds the tasks to judge.
     * @param userId the owner of the rows.
     * @param verb the edge kind that blocks.
     */
    @Query(
        """
        SELECT DISTINCT d.task_id FROM task_dependencies d
        JOIN tasks b ON b.id = d.depends_on_task_id AND b.user_id = :userId
        WHERE d.task_id IN (:taskIds) AND d.verb = :verb
          AND b.completed_at IS NULL AND b.archived_at IS NULL
        """,
    )
    suspend fun blockedTaskIdsForUser(
        taskIds: List<String>,
        userId: String,
        verb: String,
    ): List<String>

    /**
     * The still-open prerequisites of [taskId] — the rows, not just their ids.
     *
     * The confirmation a refused close shows names the prerequisites, so the
     * titles have to come with them. This is the same predicate
     * [blockedTaskIdsForUser] applies, read for one task: a prerequisite that is
     * finished, trashed, or gone is not in the way.
     *
     * The scope is resolved through the primary key on both sides: the task the
     * edge hangs on, and the blocker. The owner filter on the blocker stays out
     * of the join clause — an owner filter there lets SQLite drive the read
     * from the owner's whole task list — and becomes an `EXISTS` over the same
     * primary key. Measured on a restored 100k-task dataset: 318 ms per read
     * as raw SQL, 0.04 ms after the rewrite — see
     * `docs/architecture/dependency-query-performance.md`.
     *
     * @param taskId the task whose prerequisites are asked about.
     * @param userId the owner of both rows.
     * @param verb the edge kind that blocks.
     */
    @Query(
        """
        SELECT b.* FROM task_dependencies d
        JOIN tasks t ON t.id = d.task_id AND t.user_id = :userId
        JOIN tasks b ON b.id = d.depends_on_task_id
        WHERE d.task_id = :taskId AND d.verb = :verb
          AND EXISTS (SELECT 1 FROM tasks ob WHERE ob.id = b.id AND ob.user_id = :userId)
          AND b.completed_at IS NULL AND b.archived_at IS NULL
        """,
    )
    suspend fun blockingTasksForUser(
        taskId: String,
        userId: String,
        verb: String,
    ): List<TaskEntity>
}

/**
 * Tag cross-reference reads and writes.
 */
interface TaskTagLinkQueries {
    /**
     * Inserts a tag cross-ref only when the owning task belongs to [userId].
     *
     * Returns `Unit` because Room only permits `Unit`/`Long` from INSERT
     * queries, and a rejected insert reports `-1` rather than a row count. The
     * `WHERE EXISTS` clause is the actual enforcement: for a foreign task
     * nothing is written, silently. Callers that need to surface that failure
     * must check task ownership first.
     *
     * The unscoped [upsertTagCrossRef] is kept solely for the backup-restore
     * path, which imports rows belonging to arbitrary users.
     */
    @Query(
        """
        INSERT OR REPLACE INTO task_tags (task_id, tag_id)
        SELECT :taskId, :tagId
        WHERE EXISTS (SELECT 1 FROM tasks WHERE id = :taskId AND user_id = :userId)
        """,
    )
    suspend fun upsertTagCrossRefForUser(
        taskId: String,
        tagId: String,
        userId: String,
    )

    /** Unscoped variant — backup-restore path only. See [upsertTagCrossRefForUser]. */
    @Upsert
    suspend fun upsertTagCrossRef(ref: TaskTagCrossRef)

    @Query(
        """
        DELETE FROM task_tags
        WHERE task_id = :taskId AND tag_id = :tagId
        AND EXISTS (SELECT 1 FROM tasks WHERE id = :taskId AND user_id = :userId)
        """,
    )
    suspend fun removeTagRefForUser(
        taskId: String,
        tagId: String,
        userId: String,
    ): Int

    @Query("SELECT tag_id FROM task_tags WHERE task_id = :taskId")
    fun getTagIdsForTask(taskId: String): Flow<List<String>>

    /**
     * The tag ids of one task, scoped to the owning task's user; the cross-ref
     * table has no `user_id`.
     *
     * The scope is resolved through the task's own row, not through the list of
     * the user's task ids: that list is the whole task table, and SQLite builds
     * it again for every read — so each read of one task's tags cost a scan of
     * every task the user owns. Measured on restored synthetic datasets: 10.8 ms
     * per read as raw SQL on a 10k-task profile, 131.3 ms on a 50k one and
     * 234.2 ms on an 80k one; 0.02–0.06 ms after rewriting the query as a
     * primary-key join on `tasks.id` — see
     * `docs/architecture/dependency-query-performance.md`.
     */
    @Query(
        """
        SELECT tt.tag_id FROM task_tags tt
        JOIN tasks t ON t.id = tt.task_id
        WHERE tt.task_id = :taskId AND t.user_id = :userId
        """,
    )
    fun getTagIdsForUser(
        taskId: String,
        userId: String,
    ): Flow<List<String>>

    /**
     * The tag ids of one task, read once — for a writer that is inside a
     * transaction.
     *
     * [getTagIdsForUser] is a Flow: it is observed outside the transaction the
     * writer is in, so it cannot see the cross-ref changes that transaction has
     * made itself. A writer that decides what to write from the tags the row
     * carries reads them here, where the read runs on the transaction's own
     * connection.
     */
    @Query(
        """
        SELECT tt.tag_id FROM task_tags tt
        JOIN tasks t ON t.id = tt.task_id
        WHERE tt.task_id = :taskId AND t.user_id = :userId
        """,
    )
    suspend fun getTagIdsForUserOnce(
        taskId: String,
        userId: String,
    ): List<String>
}

/**
 * Task dependency reads and writes.
 */
interface TaskDependencyQueries {
    // ── Task dependencies ─────────────────────────────────────────────────────
    //
    // Two projections of the same graph, and they answer different questions.
    //
    // The **ordering graph** is every edge, whatever its verb: it is the shape
    // of "what comes before what", and it is where a cycle is looked for.
    // The **blocking graph** is the `BLOCKS` edges only: they are the ones
    // that make a task wait, and the only ones that refuse a close.
    //
    // A relation that does not make a task wait — "follows up on", "duplicates"
    // — still orders the work, so it takes part in the cycle analysis, and it
    // still leaves the task free to be closed. The two answers are not the
    // same, and the difference is the point: two tasks that follow up on each
    // other are in a cycle of order, and neither of them is waiting.

    /**
     * The ids of every edge of [taskId], whatever its verb — the **ordering
     * graph**.
     *
     * Scoped to the owning task's user; the cross-ref table has no `user_id`.
     *
     * The scope is resolved through the task's own row, not through the list of
     * the user's task ids: that list is the whole task table, and SQLite builds
     * it again for every read — so each read of one task's edges cost a scan of
     * every task the user owns. Measured on a restored 100k-task dataset: 351 ms
     * per read through this method, 367 ms as the same raw SQL.
     */
    @Query(
        """
        SELECT d.depends_on_task_id FROM task_dependencies d
        JOIN tasks t ON t.id = d.task_id
        WHERE d.task_id = :taskId AND t.user_id = :userId
        """,
    )
    fun getOrderingEdgeIdsForUser(
        taskId: String,
        userId: String,
    ): Flow<List<String>>

    /**
     * The ids of the edges of [taskId] that make it wait — the **blocking
     * graph**.
     *
     * [verb] is the verb that blocks (`BLOCKS`); the other verbs order the
     * work without making the task wait for it. This is the projection the
     * close rule reads, and the one the badge means.
     *
     * The scope is resolved through the task's own row, not through the list of
     * the user's task ids: that list is the whole task table, and SQLite builds
     * it again for every read — so each read of one task's edges cost a scan of
     * every task the user owns. Measured on a restored 100k-task dataset: 235 ms
     * per read as raw SQL, 0.06 ms after rewriting the query as a primary-key
     * join on `tasks.id` — see
     * `docs/architecture/dependency-query-performance.md`.
     */
    @Query(
        """
        SELECT d.depends_on_task_id FROM task_dependencies d
        JOIN tasks t ON t.id = d.task_id
        WHERE d.task_id = :taskId AND d.verb = :verb AND t.user_id = :userId
        """,
    )
    fun getBlockingEdgeIdsForUser(
        taskId: String,
        userId: String,
        verb: String,
    ): Flow<List<String>>

    /**
     * The ids of the edges of [taskId] with the given verb — read once, for a
     * writer that is inside a transaction.
     *
     * [getBlockingEdgeIdsForUser] is a Flow: it is observed outside the transaction
     * the writer is in, so it cannot see what that transaction has written. A
     * writer that assembles the row it is about to write reads the edges here,
     * where the read runs on the transaction's own connection.
     */
    @Query(
        """
        SELECT d.depends_on_task_id FROM task_dependencies d
        JOIN tasks t ON t.id = d.task_id
        WHERE d.task_id = :taskId AND d.verb = :verb AND t.user_id = :userId
        """,
    )
    suspend fun getBlockingEdgeIdsForUserOnce(
        taskId: String,
        userId: String,
        verb: String,
    ): List<String>

    /**
     * Every edge of [taskId] with its verb — read once, for a writer that is inside a
     * transaction.
     *
     * The same reason as [getBlockingEdgeIdsForUserOnce]: a Flow is observed outside
     * the transaction the writer is in, so it cannot see what that transaction has
     * written. A writer that replaces the whole edge set reads them here.
     */
    @Query(
        """
        SELECT td.task_id, td.depends_on_task_id, td.verb FROM task_dependencies td
        JOIN tasks t ON t.id = td.task_id
        WHERE td.task_id = :taskId AND t.user_id = :userId
        """,
    )
    suspend fun getTypedDependenciesForUserOnce(
        taskId: String,
        userId: String,
    ): List<TaskDependencyCrossRef>

    /**
     * Inserts a dependency cross-ref only when the owning task belongs to [userId].
     * Returns `Unit` — see [upsertTagCrossRefForUser] for why the rejected case
     * cannot report a count. The unscoped [upsertDependency] is kept solely for
     * the backup-restore path.
     *
     * Uses `verb = 'BLOCKS'` as the default for backward compatibility.
     */
    @Query(
        """
        INSERT OR REPLACE INTO task_dependencies (task_id, depends_on_task_id, verb)
        SELECT :taskId, :depId, :verb
        WHERE EXISTS (SELECT 1 FROM tasks WHERE id = :taskId AND user_id = :userId)
        """,
    )
    suspend fun upsertDependencyForUser(
        taskId: String,
        depId: String,
        verb: String,
        userId: String,
    )

    /** Unscoped variant — backup-restore path only. See [upsertDependencyForUser]. */
    @Upsert
    suspend fun upsertDependency(ref: TaskDependencyCrossRef)

    @Query(
        """
        DELETE FROM task_dependencies
        WHERE task_id = :taskId AND depends_on_task_id = :depId
        AND EXISTS (SELECT 1 FROM tasks WHERE id = :taskId AND user_id = :userId)
        """,
    )
    suspend fun removeDependencyForUser(
        taskId: String,
        depId: String,
        userId: String,
    ): Int

    /**
     * Removes a specific verb edge between [taskId] and [depId].
     */
    @Query(
        """
        DELETE FROM task_dependencies
        WHERE task_id = :taskId AND depends_on_task_id = :depId AND verb = :verb
        AND EXISTS (SELECT 1 FROM tasks WHERE id = :taskId AND user_id = :userId)
        """,
    )
    suspend fun removeDependencyForVerb(
        taskId: String,
        depId: String,
        verb: String,
        userId: String,
    ): Int

    /**
     * Returns all dependency edges for [taskId] including their verb, scoped to [userId].
     *
     * Scoped through the task's own row, like [getOrderingEdgeIdsForUser] and
     * [getBlockingEdgeIdsForUser]: the user's task list is the whole task table,
     * and SQLite builds it again for every read. Measured on a restored
     * 100k-task dataset: 309 ms per read as raw SQL, 0.05 ms as a primary-key
     * join on `tasks.id`.
     */
    @Query(
        """
        SELECT td.task_id, td.depends_on_task_id, td.verb FROM task_dependencies td
        JOIN tasks t ON t.id = td.task_id
        WHERE td.task_id = :taskId AND t.user_id = :userId
        """,
    )
    fun observeTypedDependenciesForUser(
        taskId: String,
        userId: String,
    ): Flow<List<TaskDependencyCrossRef>>

    @Query(
        """
        DELETE FROM task_dependencies
        WHERE task_id = :taskId
        AND EXISTS (SELECT 1 FROM tasks WHERE id = :taskId AND user_id = :userId)
        """,
    )
    suspend fun clearDependenciesForUser(
        taskId: String,
        userId: String,
    ): Int
}

/**
 * Outgoing link writes and backlink reads.
 */
interface TaskOutgoingLinkQueries {
    // ── Outgoing links ─────────────────────────────────────────────────────────

    @Query("UPDATE tasks SET outgoing_links = :linksJson, updated_at = :updatedAt WHERE id = :id AND user_id = :userId")
    suspend fun setOutgoingLinksForUser(
        id: String,
        linksJson: String,
        updatedAt: Long,
        userId: String,
    ): Int

    /**
     * Returns tasks whose `outgoing_links` hold [url] — the whole link — for the current user.
     *
     * The match is **exact**: the stored `outgoing_links` JSON array must hold [url] as one
     * of its elements, character for character — same scheme, same identifier, same case.
     * The query walks the array with `json_each` and compares the elements with `=`, so a
     * `%` or `_` inside an identifier stays a literal character.
     *
     * It used to be a `LIKE` substring match, which was wrong in three ways at once:
     * `LIKE` is case-insensitive for ASCII, it reads `%` and `_` as wildcards (and the
     * identifier grammar allows `_`), and the pattern had no closing delimiter — so a
     * stored `task://abc` also answered a query for `task://ABC`, `task://a_c` and
     * `task://abcd`.
     *
     * @param url the whole link to look for, e.g. `task://<id>`, built by the caller from
     *   the shared link grammar (`InternalLinks.urlFor`) — the bare identifier is not a
     *   link, and the scheme is part of the URL: a query for `task://abc` does not match
     *   a stored `note://abc`.
     */
    @Query(
        """
        SELECT * FROM tasks
        WHERE user_id = :userId
        AND archived_at IS NULL
        AND EXISTS (
            SELECT 1
            FROM json_each(
                CASE WHEN json_valid(tasks.outgoing_links) THEN tasks.outgoing_links ELSE '[]' END
            ) AS link
            WHERE link.value = :url
        )
        LIMIT 20
        """,
    )
    suspend fun getBacklinkTasks(
        url: String,
        userId: String,
    ): List<TaskEntity>
}

/**
 * Owner-scoped erase, backup and archive writes.
 */
interface TaskLifecycleQueries {
    @Query("SELECT * FROM tasks WHERE user_id = :userId")
    suspend fun listAllForUser(userId: String): List<TaskEntity>

    // ── Profile-scoped wipe ─────────────────────────────────────────────────────
    //
    // A sweep that enumerates the *live* rows cannot empty a profile: every
    // archived row survives it and turns up in the next run's trash — the
    // previous run's state, seen by the next one. These statements reach every
    // row the profile owns, whatever its archived state, and the cross-references
    // that point at those rows go with them.

    /**
     * Hard-deletes every task row owned by [userId] — archived and trashed rows
     * included.
     *
     * Hard, not soft: the archive (`softDelete`) is how a *finished* task is
     * kept, and it is exactly what makes a wiped profile still show rows. This
     * statement is the "the profile holds no tasks" wipe.
     *
     * @return the number of rows removed.
     */
    @Query("DELETE FROM tasks WHERE user_id = :userId")
    suspend fun deleteAllForUser(userId: String): Int

    /**
     * Hard-deletes one task row of [userId].
     *
     * The single-row counterpart of [deleteAllForUser]: a change in a backup that
     * says a task is gone says **which** task, and a statement that cannot be
     * aimed at one row would take the rest of the profile with it.
     *
     * @return the number of rows removed.
     */
    @Query("DELETE FROM tasks WHERE id = :id AND user_id = :userId")
    suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int

    /**
     * Detaches the children of a task that is gone.
     *
     * The tasks table carries no foreign key and no cascade: a child that keeps
     * its link to a task that is not there any more points at nothing, and a
     * dangling parent id hides the child from every list that asks for top-level
     * tasks. So the link is taken away when the parent goes.
     *
     * @return the number of rows detached.
     */
    @Query("UPDATE tasks SET parent_task_id = NULL WHERE parent_task_id = :parentId AND user_id = :userId")
    suspend fun clearParentLinksForUser(
        parentId: String,
        userId: String,
    ): Int

    /**
     * Removes the tag cross-references of every task owned by [userId].
     *
     * The references live in their own table and carry no owner column, so
     * deleting the tasks leaves them behind — pointing at tasks that are gone.
     */
    @Query("DELETE FROM task_tags WHERE task_id IN (SELECT id FROM tasks WHERE user_id = :userId)")
    suspend fun deleteTagRefsForUser(userId: String): Int

    /**
     * Removes the dependency edges of every task owned by [userId], in both
     * directions: an edge this profile's task holds towards a task of another
     * profile belongs to the deleted task as much as the other way round, and
     * keeping it would leave a dangling reference to a task that is gone.
     */
    @Query(
        """
        DELETE FROM task_dependencies
        WHERE task_id IN (SELECT id FROM tasks WHERE user_id = :userId)
        OR depends_on_task_id IN (SELECT id FROM tasks WHERE user_id = :userId)
        """,
    )
    suspend fun deleteDependenciesForUser(userId: String): Int

    /**
     * Removes the checklist items of every task owned by [userId].
     *
     * The items are rows of their own table and carry no owner column, so the
     * tasks they belong to can be deleted without taking them along. The table
     * is [ChecklistDao]'s, but the rows are reachable only through a task, and
     * the wipe that empties the tasks is this one.
     *
     * @return the number of rows removed.
     */
    @Query("DELETE FROM checklist_items WHERE task_id IN (SELECT id FROM tasks WHERE user_id = :userId)")
    suspend fun deleteChecklistItemsForUser(userId: String): Int

    // ── Owner-scoped erase ──────────────────────────────────────────────────────
    //
    // See `OwnerEraseDao` — the deletes live there, grouped by operation rather than
    // scattered across the eight DAOs that own the tables. They have an order that is
    // load-bearing, and an order is easier to keep correct in one place.
    //
    // See ADR 2026-10-06-a-profile-is-owned-and-an-erase-resolves-its-ids-first.

    // ── Backup symmetry (restore symmetry for export) ──────────────────────────

    @Query("SELECT * FROM task_dependencies WHERE task_id IN (SELECT id FROM tasks WHERE user_id = :userId)")
    suspend fun listAllDependenciesForUser(userId: String): List<TaskDependencyCrossRef>

    @Query("SELECT * FROM task_tags WHERE task_id IN (SELECT id FROM tasks WHERE user_id = :userId)")
    suspend fun listAllTagsForUser(userId: String): List<TaskTagCrossRef>

    /**
     * Archives completed tasks **for one user only**.
     *
     * The previous unscoped form swept every user's completed tasks in a single
     * UPDATE, which is a cross-user write. Kept user-scoped by construction.
     */
    @Query(
        """
        UPDATE tasks SET archived_at = :ts, updated_at = :ts
        WHERE user_id = :userId AND completed_at IS NOT NULL AND archived_at IS NULL
        """,
    )
    suspend fun archiveCompletedForUser(
        ts: Long,
        userId: String,
    ): Int

    /**
     * The number of rows [archiveCompletedForUser] would move: completed and not
     * archived, for one user.
     *
     * A projection rather than a read of the rows. The Archive screen needs one
     * number to label its bulk action and to refuse an empty sweep; loading every
     * live task with its tags and blocking edges to count the completed ones pays
     * for rows the count never shows.
     */
    @Query(
        """
        SELECT COUNT(*) FROM tasks
        WHERE user_id = :userId AND completed_at IS NOT NULL AND archived_at IS NULL
        """,
    )
    fun watchArchivableCountForUser(userId: String): Flow<Int>
}

/**
 * Selector-scoped cross-reference observations.
 */
interface TaskCrossRefObservations {
    // ── Selector-scoped cross-references ────────────────────────────────────────
    //
    // The [observeTagCrossRefs] / [observeDependencyCrossRefs] pair answers "every
    // edge of this profile". A screen that shows one task asked the same question and
    // paid for the whole profile's edges: on a 50k profile that is ~75k tag refs and
    // 5k dependency refs materialised to find the handful belonging to the open task.
    //
    // These read the edges of the rows behind a *selector* — the subtasks of one
    // parent, the members of one series — as a **subquery**, not as a bound id list.
    // The id list was the obvious shape and the wrong one: `IN (:taskIds)` binds one
    // host parameter per row, and SQLite refuses a statement past its ceiling
    // (`too many SQL variables`). A parent with enough subtasks would have failed
    // exactly where the read was introduced to make large profiles safe. A subquery
    // has no such ceiling — it names the parent, not its children.
    //
    // The profile predicate stays: the cross-ref tables carry no `user_id`, so the
    // join on the owning row is the only thing scoping them.

    /** The tag edges of [parentId]'s subtasks, scoped to the profile that owns them. */
    @Query(
        """
        SELECT * FROM task_tags
        WHERE task_id IN (
            SELECT id FROM tasks
            WHERE parent_task_id = :parentId AND user_id = :userId AND archived_at IS NULL
        )
        """,
    )
    fun observeTagCrossRefsOfSubtasks(
        parentId: String,
        userId: String,
    ): Flow<List<TaskTagCrossRef>>

    /** The dependency edges, of every verb, of [parentId]'s subtasks. */
    @Query(
        """
        SELECT * FROM task_dependencies
        WHERE task_id IN (
            SELECT id FROM tasks
            WHERE parent_task_id = :parentId AND user_id = :userId AND archived_at IS NULL
        )
        """,
    )
    fun observeDependencyCrossRefsOfSubtasks(
        parentId: String,
        userId: String,
    ): Flow<List<TaskDependencyCrossRef>>

    /** The tag edges of the members of [seriesId], scoped to their profile. */
    @Query(
        """
        SELECT * FROM task_tags
        WHERE task_id IN (
            SELECT id FROM tasks WHERE series_id = :seriesId AND user_id = :userId
        )
        """,
    )
    fun observeTagCrossRefsOfSeries(
        seriesId: String,
        userId: String,
    ): Flow<List<TaskTagCrossRef>>

    /** The dependency edges, of every verb, of the members of [seriesId]. */
    @Query(
        """
        SELECT * FROM task_dependencies
        WHERE task_id IN (
            SELECT id FROM tasks WHERE series_id = :seriesId AND user_id = :userId
        )
        """,
    )
    fun observeDependencyCrossRefsOfSeries(
        seriesId: String,
        userId: String,
    ): Flow<List<TaskDependencyCrossRef>>

    /**
     * Non-suspend Flow of all tag cross-references for the given [userId].
     * Room emits a new collection whenever any row changes.
     */
    @Query("SELECT * FROM task_tags WHERE task_id IN (SELECT id FROM tasks WHERE user_id = :userId)")
    fun observeTagCrossRefs(userId: String): Flow<List<TaskTagCrossRef>>

    /**
     * Non-suspend Flow of all dependency cross-references for the given [userId].
     * Room emits a new collection whenever any row changes.
     */
    @Query("SELECT * FROM task_dependencies WHERE task_id IN (SELECT id FROM tasks WHERE user_id = :userId)")
    fun observeDependencyCrossRefs(userId: String): Flow<List<TaskDependencyCrossRef>>
}

@Dao
interface NoteDao {
    @Query(
        "SELECT * FROM notes WHERE user_id = :userId AND archived_at IS NULL AND deleted_at IS NULL ORDER BY is_pinned DESC, sort_order ASC, updated_at DESC",
    )
    fun watchAll(userId: String): Flow<List<NoteEntity>>

    @Query(
        "SELECT * FROM notes WHERE user_id = :userId AND is_pinned = 1 AND archived_at IS NULL AND deleted_at IS NULL ORDER BY pinned_at DESC",
    )
    fun watchPinned(userId: String): Flow<List<NoteEntity>>

    @Query(
        "SELECT * FROM notes WHERE user_id = :userId AND archived_at IS NOT NULL AND deleted_at IS NULL ORDER BY archived_at DESC",
    )
    fun watchArchived(userId: String): Flow<List<NoteEntity>>

    @Query(
        "SELECT * FROM notes WHERE user_id = :userId AND parent_note_id IS NULL AND is_folder = 0 AND archived_at IS NULL AND deleted_at IS NULL ORDER BY sort_order ASC, updated_at DESC",
    )
    fun watchRootNotes(userId: String): Flow<List<NoteEntity>>

    /**
     * Observe direct child notes of a folder, scoped to [userId].
     *
     * The caller is responsible for ensuring [parentId] itself belongs to [userId];
     * this query only filters the returned children.
     */
    @Query(
        "SELECT * FROM notes WHERE parent_note_id = :parentId AND user_id = :userId AND archived_at IS NULL AND deleted_at IS NULL ORDER BY sort_order ASC, title ASC",
    )
    fun watchChildrenForUser(
        parentId: String,
        userId: String,
    ): Flow<List<NoteEntity>>

    @Query("SELECT * FROM notes WHERE id = :id AND user_id = :userId")
    fun watchByIdForUser(
        id: String,
        userId: String,
    ): Flow<NoteEntity?>

    @Query("SELECT * FROM notes WHERE id = :id AND user_id = :userId")
    suspend fun getByIdForUser(
        id: String,
        userId: String,
    ): NoteEntity?

    @Upsert
    suspend fun upsert(note: NoteEntity)

    // ── Ownership-scoped mutations ────────────────────────────────────────────
    //
    // Same contract as TaskDao: every mutation takes a `userId` and returns the
    // affected row count, so `0` is a failed write rather than a silent success.
    // See docs/decisions/2026-09-27-write-layer-soundness.md.

    /** Atomic update — does NOT require a prior read. */
    @Query(
        "UPDATE notes SET title = :title, body_markdown = :markdown, body_html = :html, word_count = :wordCount, char_count = :charCount, updated_at = :updatedAt WHERE id = :id AND user_id = :userId",
    )
    suspend fun updateContentForUser(
        id: String,
        title: String,
        markdown: String,
        html: String,
        wordCount: Int,
        charCount: Int,
        updatedAt: Long,
        userId: String,
    ): Int

    /**
     * Writes a note's content **only if** the stored version is the one expected.
     *
     * The version predicate is in the statement, not in a read before it: a
     * read-then-write leaves a window in which another writer commits, and the write
     * then replaces an edit it never saw. Returns `0` rows when the note moved, which
     * the caller reports as a stale change rather than treating as success.
     */
    @Query(
        """
        UPDATE notes
        SET title = :title,
            body_markdown = :markdown,
            body_html = :html,
            word_count = :wordCount,
            char_count = :charCount,
            updated_at = :updatedAt
        WHERE id = :id
          AND user_id = :userId
          AND updated_at = :expectedUpdatedAt
        """,
    )
    suspend fun updateContentIfVersion(
        id: String,
        title: String,
        markdown: String?,
        html: String?,
        wordCount: Int,
        charCount: Int,
        updatedAt: Long,
        expectedUpdatedAt: Long,
        userId: String,
    ): Int

    @Query(
        "UPDATE notes SET is_pinned = :pinned, pinned_at = :pinnedAt, updated_at = :ts WHERE id = :id AND user_id = :userId",
    )
    suspend fun setPinnedForUser(
        id: String,
        pinned: Boolean,
        pinnedAt: Long?,
        ts: Long,
        userId: String,
    ): Int

    @Query("UPDATE notes SET archived_at = :ts, updated_at = :ts WHERE id = :id AND user_id = :userId")
    suspend fun archiveForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int

    @Query("UPDATE notes SET archived_at = NULL, updated_at = :ts WHERE id = :id AND user_id = :userId")
    suspend fun unarchiveForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int

    @Query("UPDATE notes SET color = :color, updated_at = :ts WHERE id = :id AND user_id = :userId")
    suspend fun setColorForUser(
        id: String,
        color: Int?,
        ts: Long,
        userId: String,
    ): Int

    @Query("UPDATE notes SET sort_order = :sortOrder, updated_at = :ts WHERE id = :id AND user_id = :userId")
    suspend fun setSortOrderForUser(
        id: String,
        sortOrder: Int,
        ts: Long,
        userId: String,
    ): Int

    @Query("UPDATE notes SET deleted_at = :ts, updated_at = :ts WHERE id = :id AND user_id = :userId")
    suspend fun softDeleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int

    @Query("UPDATE notes SET deleted_at = NULL, updated_at = :ts WHERE id = :id AND user_id = :userId")
    suspend fun restoreForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int

    @Query("SELECT * FROM notes WHERE user_id = :userId")
    suspend fun listAllForUser(userId: String): List<NoteEntity>

    /**
     * Hard-deletes every note row owned by [userId] — deleted and archived rows
     * included.
     *
     * `watchAll` reports the live notes only, so a sweep built on it leaves the
     * deleted and archived ones behind. One statement over `user_id` reaches
     * every row the profile owns.
     *
     * @return the number of rows removed.
     */
    @Query("DELETE FROM notes WHERE user_id = :userId")
    suspend fun deleteAllForUser(userId: String): Int

    /**
     * Hard-deletes one note row of [userId].
     *
     * The single-row counterpart of [deleteAllForUser]: a change in a backup that
     * says a note is gone says **which** note, and a statement that cannot be
     * aimed at one row would take the rest of the profile with it.
     *
     * @return the number of rows removed.
     */
    @Query("DELETE FROM notes WHERE id = :id AND user_id = :userId")
    suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int

    @Query("UPDATE notes SET outgoing_links = :linksJson, updated_at = :updatedAt WHERE id = :id AND user_id = :userId")
    suspend fun setOutgoingLinksForUser(
        id: String,
        linksJson: String,
        updatedAt: Long,
        userId: String,
    ): Int

    /**
     * Returns notes whose `outgoing_links` hold [url] — the whole link — for the current user.
     *
     * The match is **exact**: the stored `outgoing_links` JSON array must hold [url] as one
     * of its elements, character for character. See [TaskDao.getBacklinkTasks] for why the
     * `LIKE` substring match this replaces was wrong.
     *
     * @param url the whole link to look for, e.g. `note://<id>`, built by the caller from
     *   the shared link grammar (`InternalLinks.urlFor`) — the bare identifier is not a
     *   link, and the scheme is part of the URL.
     */
    @Query(
        """
        SELECT * FROM notes
        WHERE user_id = :userId
        AND deleted_at IS NULL
        AND EXISTS (
            SELECT 1
            FROM json_each(
                CASE WHEN json_valid(notes.outgoing_links) THEN notes.outgoing_links ELSE '[]' END
            ) AS link
            WHERE link.value = :url
        )
        LIMIT 20
        """,
    )
    suspend fun getBacklinkNotes(
        url: String,
        userId: String,
    ): List<NoteEntity>

    /**
     * Returns notes attached to the given taskId (notes.task_id = :taskId), for the current user.
     * Uses the indexed [task_id] column for O(log n) lookups.
     *
     * The order is `created_at DESC, id ASC`: the id breaks the tie, so two notes
     * written in the same second cannot swap places between two reads — and a reader
     * that picks "the newest" of them picks the same one every time.
     */
    @Query(
        """
        SELECT * FROM notes
        WHERE task_id = :taskId
          AND user_id = :userId
          AND deleted_at IS NULL
        ORDER BY created_at DESC, id ASC
        LIMIT 50
        """,
    )
    fun watchByTaskForUser(
        taskId: String,
        userId: String,
    ): Flow<List<NoteEntity>>

    /**
     * Returns the newest **plain** notes attached to [taskId], at most [limit] of them.
     *
     * [watchByTaskForUser] is the logbook's read and answers with every attached note of
     * any kind. A brief is a plain note, and asking for one through the logbook's read
     * would filter *after* its `LIMIT 50`: a task with fifty newer daily notes would
     * then report that it has no brief at all. The kind is part of the question, so it
     * belongs in the statement.
     */
    @Query(
        """
        SELECT * FROM notes
        WHERE task_id = :taskId
          AND user_id = :userId
          AND deleted_at IS NULL
          AND archived_at IS NULL
          AND kind = 'Plain'
          AND is_folder = 0
        ORDER BY created_at DESC, id ASC
        LIMIT :limit
        """,
    )
    fun watchPlainAttachedToTaskForUser(
        taskId: String,
        userId: String,
        limit: Int,
    ): Flow<List<NoteEntity>>

    /**
     * Returns the notes attached to the tasks of one project, newest first, at most
     * [limit] of them.
     *
     * The membership is decided in SQL — `notes.task_id → tasks.project_id` — so the
     * read is bounded by [limit] and the caller's list of task ids never reaches the
     * statement: a project with hundreds of tasks does not become a statement with
     * hundreds of parameters.
     *
     * The order is `created_at DESC, id ASC`: the id breaks the tie, so two calls
     * cannot swap two notes written in the same second.
     */
    @Query(
        """
        SELECT notes.* FROM notes
        INNER JOIN tasks ON notes.task_id = tasks.id
        WHERE tasks.project_id = :projectId
          AND tasks.user_id = :userId
          AND tasks.archived_at IS NULL
          AND notes.user_id = :userId
          AND notes.deleted_at IS NULL
        ORDER BY notes.created_at DESC, notes.id ASC
        LIMIT :limit
        """,
    )
    fun watchByProjectForUser(
        projectId: String,
        userId: String,
        limit: Int,
    ): Flow<List<NoteEntity>>

    /**
     * Counts the notes attached to the tasks of one project — the total behind the
     * page [watchByProjectForUser] returns.
     *
     * Same membership, no limit: the count is what makes a cut page say that it is
     * cut.
     */
    @Query(
        """
        SELECT COUNT(*) FROM notes
        INNER JOIN tasks ON notes.task_id = tasks.id
        WHERE tasks.project_id = :projectId
          AND tasks.user_id = :userId
          AND tasks.archived_at IS NULL
          AND notes.user_id = :userId
          AND notes.deleted_at IS NULL
        """,
    )
    suspend fun countByProjectForUser(
        projectId: String,
        userId: String,
    ): Int

    /**
     * Returns the notes attached **directly** to a project, newest first, at most
     * [limit] of them.
     *
     * [watchByProjectForUser] answers a different question: the notes of the
     * project's *tasks*. This one reads `notes.project_id`, the attachment that
     * belongs to the project itself — the shape a project brief has. The two are
     * separate because a note that hangs on the project is not a note that hangs on
     * one of its tasks, and a read that merged them could not name which one it
     * returned.
     *
     * `kind = 'Plain'` because this attachment is not the brief's alone: a project's
     * daily note carries the same `project_id` and is a `Daily`. A reader that took the
     * newest attached note without asking its kind would hand a daily journal to
     * whoever asked for the brief, and a caller that then writes the extraction over it
     * loses the journal.
     */
    @Query(
        """
        SELECT * FROM notes
        WHERE project_id = :projectId
          AND user_id = :userId
          AND deleted_at IS NULL
          AND archived_at IS NULL
          AND kind = 'Plain'
          AND is_folder = 0
        ORDER BY created_at DESC, id ASC
        LIMIT :limit
        """,
    )
    fun watchAttachedToProjectForUser(
        projectId: String,
        userId: String,
        limit: Int,
    ): Flow<List<NoteEntity>>

    /**
     * Returns the Knowledge articles attached **directly** to a project, newest first,
     * at most [limit] of them.
     *
     * An article is a plain, non-folder note attached to the project that carries the
     * `## Sources` section — see
     * [com.singularity.todo.feature.notes.KnowledgeArticle]. One project may own many
     * of them, and each is a note with its own id.
     *
     * The classification is part of the statement, not a filter over its result: the
     * `LIMIT` is applied to the *articles*, so an older article cannot disappear
     * behind newer ordinary notes. A read that filtered afterwards would answer "no
     * articles" for a project that has one.
     *
     * The order is `created_at DESC, id ASC`: the id breaks the tie, so two calls
     * cannot swap two articles written in the same second.
     *
     * An article hangs on **one** owner. A note attached to a project *and* to a task
     * is in neither library: the note model says a note hangs on a project or on a
     * task, never on both, and a row that says otherwise would answer two questions
     * with the same article.
     */
    @Query(
        """
        SELECT * FROM notes
        WHERE project_id = :projectId
          AND task_id IS NULL
          AND user_id = :userId
          AND deleted_at IS NULL
          AND archived_at IS NULL
          AND kind = 'Plain'
          AND is_folder = 0
          AND """ + KnowledgeArticle.SQL_MARKER + """
        ORDER BY created_at DESC, id ASC
        LIMIT :limit
        """,
    )
    fun watchKnowledgeArticlesForProjectForUser(
        projectId: String,
        userId: String,
        limit: Int,
    ): Flow<List<NoteEntity>>

    /**
     * Returns the Knowledge articles attached **directly** to a task, newest first, at
     * most [limit] of them.
     *
     * The same contract as [watchKnowledgeArticlesForProjectForUser], for the other
     * owner: an article of a task hangs on the task, and the notes of the task's
     * project are a different question.
     *
     * One owner, again: a note attached to a task *and* to a project is in neither
     * library, for the same reason.
     */
    @Query(
        """
        SELECT * FROM notes
        WHERE task_id = :taskId
          AND project_id IS NULL
          AND user_id = :userId
          AND deleted_at IS NULL
          AND archived_at IS NULL
          AND kind = 'Plain'
          AND is_folder = 0
          AND """ + KnowledgeArticle.SQL_MARKER + """
        ORDER BY created_at DESC, id ASC
        LIMIT :limit
        """,
    )
    fun watchKnowledgeArticlesForTaskForUser(
        taskId: String,
        userId: String,
        limit: Int,
    ): Flow<List<NoteEntity>>

    /**
     * Returns notes whose `outgoing_links` hold [url] — the whole link — for the current user.
     * [watchByTaskForUser] should be preferred for new code — this method is kept for backward
     * compatibility with existing wikilink-only notes.
     *
     * The match is **exact**: the stored `outgoing_links` JSON array must hold [url] as one
     * of its elements, character for character. See [TaskDao.getBacklinkTasks] for why the
     * `LIKE` substring match this replaces was wrong.
     *
     * @param url the whole link to look for, e.g. `task://<id>`, built by the caller from
     *   the shared link grammar (`InternalLinks.urlFor`) — the bare identifier is not a
     *   link, and the scheme is part of the URL.
     *
     * @deprecated Use [watchByTaskForUser] which uses the indexed task_id column.
     */
    @Query(
        """
        SELECT * FROM notes
        WHERE user_id = :userId
        AND deleted_at IS NULL
        AND EXISTS (
            SELECT 1
            FROM json_each(
                CASE WHEN json_valid(notes.outgoing_links) THEN notes.outgoing_links ELSE '[]' END
            ) AS link
            WHERE link.value = :url
        )
        LIMIT 20
        """,
    )
    suspend fun getNotesLinkingToTask(
        url: String,
        userId: String,
    ): List<NoteEntity>

    // ── Templates and daily notes ───────────────────────────────────────────────

    /**
     * All templates (kind = TEMPLATE) for the user, ordered by title.
     */
    @Query(
        """
        SELECT * FROM notes
        WHERE user_id = :userId
        AND kind = 'Template'
        AND deleted_at IS NULL
        ORDER BY title ASC
        """,
    )
    fun watchTemplates(userId: String): Flow<List<NoteEntity>>

    /**
     * Daily note for a specific date.
     * Daily notes are identified by kind = DAILY and title matching the ISO date string.
     */
    @Query(
        """
        SELECT * FROM notes
        WHERE user_id = :userId
        AND kind = 'Daily'
        AND title = :dateKey
        AND deleted_at IS NULL
        LIMIT 1
        """,
    )
    suspend fun getDailyNote(
        userId: String,
        dateKey: String,
    ): NoteEntity?

    @Query(
        """
        SELECT * FROM notes
        WHERE user_id = :userId
        AND kind = 'Daily'
        AND title = :dateKey
        AND project_id IS :projectId
        AND deleted_at IS NULL
        LIMIT 1
        """,
    )
    suspend fun getDailyNoteForProject(
        userId: String,
        dateKey: String,
        projectId: String?,
    ): NoteEntity?

    /**
     * Daily notes for a month (for calendar navigation).
     * Matches notes where title is a date string between from..to.
     */
    @Query(
        """
        SELECT * FROM notes
        WHERE user_id = :userId
        AND kind = 'Daily'
        AND title >= :from
        AND title <= :to
        AND deleted_at IS NULL
        ORDER BY title ASC
        """,
    )
    fun watchDailyNotesInRange(
        userId: String,
        from: String,
        to: String,
    ): Flow<List<NoteEntity>>

    /**
     * Update the kind of a note.
     */
    @Query("UPDATE notes SET kind = :kind, updated_at = :ts WHERE id = :id AND user_id = :userId")
    suspend fun setKindForUser(
        id: String,
        kind: String,
        ts: Long,
        userId: String,
    ): Int
}

@Dao
interface ProjectDao {
    /**
     * The projects the project list shows: the live ones, and only the open ones.
     *
     * A closed project leaves this list the way an archived task leaves the agenda
     * — it is finished, not deleted, and it is still readable by id.
     */
    @Query(
        "SELECT * FROM projects WHERE user_id = :userId AND is_deleted = 0 AND closed_at IS NULL " +
            "ORDER BY sort_order ASC, name ASC",
    )
    fun watchAll(userId: String): Flow<List<ProjectEntity>>

    /**
     * The projects the user closed: finished, not deleted, and reachable only
     * through this list.
     *
     * A closed project leaves [watchAll] — it is finished, not gone. But it has
     * to be reachable somehow: without a list of the closed ones, a project
     * closed by mistake could only be got back through one of its tasks, and a
     * project with no tasks could not be got back at all.
     */
    @Query(
        "SELECT * FROM projects WHERE user_id = :userId AND is_deleted = 0 AND closed_at IS NOT NULL " +
            "ORDER BY closed_at DESC, name ASC",
    )
    fun watchClosedForUser(userId: String): Flow<List<ProjectEntity>>

    /**
     * Every project of the profile that is not deleted — open and closed alike.
     *
     * A row of a list names its project whether or not the project was later
     * closed: a badge that vanished the moment the project was closed would be a
     * badge that lies about the work's history. [watchAll] filters closed projects
     * out because the *project list* shows what is being worked on; a badge is not
     * that list, so it reads through this.
     */
    @Query(
        "SELECT * FROM projects WHERE user_id = :userId AND is_deleted = 0 " +
            "ORDER BY sort_order ASC, name ASC",
    )
    fun watchAllIncludingClosed(userId: String): Flow<List<ProjectEntity>>

    // ─── UserId-scoped reads (Phase 2.8 fix) ──────────────────────────────────
    @Query("SELECT * FROM projects WHERE id = :id AND user_id = :userId")
    fun watchByIdForUser(
        id: String,
        userId: String,
    ): Flow<ProjectEntity?>

    @Query("SELECT * FROM projects WHERE id = :id AND user_id = :userId")
    suspend fun getByIdForUser(
        id: String,
        userId: String,
    ): ProjectEntity?

    @Query(
        "SELECT * FROM projects WHERE parent_id = :parentId AND user_id = :userId AND is_deleted = 0 " +
            "AND closed_at IS NULL ORDER BY sort_order ASC, name ASC",
    )
    fun watchByParentForUser(
        parentId: String,
        userId: String,
    ): Flow<List<ProjectEntity>>

    @Query(
        """
        SELECT p.*,
               COUNT(t.id) AS total_count,
               SUM(CASE WHEN t.completed_at IS NOT NULL THEN 1 ELSE 0 END) AS completed_count
        FROM projects p
        LEFT JOIN tasks t ON t.project_id = p.id AND t.archived_at IS NULL
        WHERE p.user_id = :userId AND p.is_deleted = 0 AND p.closed_at IS NULL
        GROUP BY p.id
        ORDER BY p.sort_order ASC, p.name ASC
    """,
    )
    fun watchAllWithCounts(userId: String): Flow<List<ProjectWithCountRow>>

    /**
     * Closes a project: stamps the moment its work was declared finished.
     *
     * A narrow UPDATE, not a row rewrite — the project may have been renamed on
     * another device since this one read it, and rewriting the row would put the
     * old name back.
     */
    @Query("UPDATE projects SET closed_at = :ts, updated_at = :ts WHERE id = :id AND user_id = :userId")
    suspend fun closeForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int

    /**
     * Opens a closed project again.
     *
     * The mirror of [closeForUser], and as narrow as it: the project may have
     * been renamed elsewhere since this device read it, and rewriting the row
     * would put the old name back.
     *
     * Only a closed project is affected — the statement says so, so reopening
     * an open project is a no-op rather than a rewrite.
     */
    @Query(
        "UPDATE projects SET closed_at = NULL, updated_at = :ts " +
            "WHERE id = :id AND user_id = :userId AND closed_at IS NOT NULL",
    )
    suspend fun reopenForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int

    @Query(
        "UPDATE projects SET name = :name, description = :description, updated_at = :ts " +
            "WHERE id = :id AND user_id = :userId",
    )
    suspend fun updateNameAndDescriptionForUser(
        id: String,
        name: String,
        description: String?,
        ts: Long,
        userId: String,
    ): Int

    @Query("UPDATE projects SET parent_id = :parentId, updated_at = :ts WHERE id = :id AND user_id = :userId")
    suspend fun setParentForUser(
        id: String,
        parentId: String?,
        ts: Long,
        userId: String,
    ): Int

    @Query("UPDATE projects SET sort_order = :sortOrder, updated_at = :ts WHERE id = :id AND user_id = :userId")
    suspend fun setSortOrderForUser(
        id: String,
        sortOrder: Int,
        ts: Long,
        userId: String,
    ): Int

    @Query(
        "UPDATE projects SET is_deleted = 0, deleted_at = NULL, updated_at = :ts WHERE id = :id AND user_id = :userId",
    )
    suspend fun restoreForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int

    @Query("SELECT * FROM projects WHERE idempotency_key = :key AND user_id = :userId LIMIT 1")
    suspend fun findByIdempotencyKeyForUser(
        key: String,
        userId: String,
    ): ProjectEntity?

    /**
     * Bumps `updated_at` without touching any column of the caller's choosing.
     *
     * For the changes that live outside `projects` but belong to the project
     * document — currently only its inherited tag groups, which are a join table.
     * Every other narrow update here stamps `updated_at` as part of its SET clause;
     * this is the same statement for a change whose columns are not on this table.
     *
     * Without it, two different inheritance states share one `updated_at`, and the
     * server's last-write-wins on that field cannot order them.
     */
    @Query("UPDATE projects SET updated_at = :ts WHERE id = :id AND user_id = :userId")
    suspend fun touchUpdatedAtForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int

    /** Case-insensitive lookup by name, used to resolve project names in query conditions. */
    @Query(
        "SELECT * FROM projects WHERE user_id = :userId AND is_deleted = 0 AND closed_at IS NULL " +
            "AND lower(name) = lower(:name) LIMIT 1",
    )
    suspend fun findByNameForUser(
        userId: String,
        name: String,
    ): ProjectEntity?

    @Upsert
    suspend fun upsert(project: ProjectEntity)

    @Query(
        "UPDATE projects SET is_deleted = 1, deleted_at = :ts, updated_at = :ts WHERE id = :id AND user_id = :userId",
    )
    suspend fun softDeleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int

    @Query("SELECT * FROM projects WHERE user_id = :userId")
    suspend fun listAllForUser(userId: String): List<ProjectEntity>

    /**
     * Hard-deletes every project row owned by [userId] — deleted rows included.
     *
     * `watchAll` reports the live projects only, so a sweep built on it leaves
     * the deleted ones behind. One statement over `user_id` reaches every row
     * the profile owns.
     *
     * @return the number of rows removed.
     */
    @Query("DELETE FROM projects WHERE user_id = :userId")
    suspend fun deleteAllForUser(userId: String): Int

    /**
     * Hard-deletes one project row of [userId].
     *
     * The single-row counterpart of [deleteAllForUser]: a change in a backup that
     * says a project is gone says **which** project, and a statement that cannot
     * be aimed at one row would take the rest of the profile with it.
     *
     * @return the number of rows removed.
     */
    @Query("DELETE FROM projects WHERE id = :id AND user_id = :userId")
    suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int
}

// The profile reset needs a bulk delete from this DAO, and the DAO was already at
// the limit. Same call as OwnerEraseDao: the rule counts a cohesive DAO's reads
// and writes, and a wipe that must reach the trashed rows needs one more.
@Suppress("TooManyFunctions")
@Dao
interface TagDao {
    @Query("SELECT * FROM tags WHERE user_id = :userId AND deleted_at IS NULL ORDER BY sort_order ASC, name ASC")
    fun watchAll(userId: String): Flow<List<TagEntity>>

    @Query("SELECT * FROM tags WHERE id = :id")
    fun watchById(id: String): Flow<TagEntity?>

    @Query("SELECT * FROM tags WHERE id = :id AND user_id = :userId AND deleted_at IS NULL")
    fun watchByIdForUser(
        id: String,
        userId: String,
    ): Flow<TagEntity?>

    @Query("SELECT * FROM tags WHERE id = :id AND user_id = :userId AND deleted_at IS NULL")
    suspend fun getByIdForUser(
        id: String,
        userId: String,
    ): TagEntity?

    /** Case-insensitive lookup by name, used to resolve tag names in query conditions. */
    @Query(
        "SELECT * FROM tags WHERE user_id = :userId AND deleted_at IS NULL " +
            "AND name_normalized = lower(trim(:name)) LIMIT 1",
    )
    suspend fun findByNameForUser(
        userId: String,
        name: String,
    ): TagEntity?

    @Upsert
    suspend fun upsert(tag: TagEntity)

    @Query("UPDATE tags SET deleted_at = :ts, updated_at = :ts WHERE id = :id AND user_id = :userId")
    suspend fun softDeleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int

    /** Restores a soft-deleted tag by clearing deletedAt. Returns row count. */
    @Query(
        "UPDATE tags SET deleted_at = NULL, updated_at = :ts " +
            "WHERE id = :id AND user_id = :userId AND deleted_at IS NOT NULL",
    )
    suspend fun restoreForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int

    @Query("SELECT * FROM tags WHERE user_id = :userId")
    suspend fun listAllForUser(userId: String): List<TagEntity>

    /**
     * Hard-deletes every tag of [userId] — trashed rows included.
     *
     * `watchAll` reports the live tags only, so a sweep built on it leaves the
     * trashed ones behind — and those are exactly the rows a previous run left.
     */
    @Query("DELETE FROM tags WHERE user_id = :userId")
    suspend fun deleteAllForUser(userId: String): Int

    /**
     * Hard-deletes one tag row of [userId].
     *
     * The single-row counterpart of [deleteAllForUser]: a change in a backup that
     * says a tag is gone says **which** tag, and a statement that cannot be aimed
     * at one row would take the rest of the profile with it.
     *
     * @return the number of rows removed.
     */
    @Query("DELETE FROM tags WHERE id = :id AND user_id = :userId")
    suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int

    /**
     * Detaches every live tag from a group being soft-deleted.
     *
     * Without this the member tags keep a `group_id` pointing at a row the user can
     * no longer see, and the tag renders as a member of a group that does not exist.
     * Scoped to the owner; returns the number of tags released.
     */
    @Query(
        """
        UPDATE tags SET group_id = NULL, updated_at = :ts
        WHERE group_id = :groupId AND user_id = :userId AND deleted_at IS NULL
        """,
    )
    suspend fun clearGroupForUser(
        groupId: String,
        ts: Long,
        userId: String,
    ): Int

    /**
     * Live members of [groupId] for [userId], read before [clearGroupForUser] so the
     * release can be pushed to sync — the tag rows changed, so the server must see it.
     */
    @Query("SELECT * FROM tags WHERE group_id = :groupId AND user_id = :userId AND deleted_at IS NULL")
    suspend fun listByGroupForUser(
        groupId: String,
        userId: String,
    ): List<TagEntity>
}

@Dao
interface ReminderDao {
    @Query("SELECT * FROM task_reminders WHERE user_id = :userId ORDER BY fire_at ASC")
    fun watchAll(userId: String): Flow<List<TaskReminderEntity>>

    /**
     * Every reminder, across every profile.
     *
     * The only query in this table with **no** `user_id` filter, and the only deliberate
     * hole in profile isolation it has. It exists for one caller: re-arming the OS alarms
     * at boot or launch, which is a device-wide operation and not a per-profile one.
     *
     * The alternative was wrong in a way that is hard to see. Arming from `watchAll`
     * (profile-scoped) means a reminder for a profile that is not active is never armed at
     * all — it fires only when its owner switches to that profile and relaunches the app.
     * The user set a reminder, the row exists, and nothing reminds them.
     *
     * Reads only. Nothing writes through this, and `ReminderRepository` exposes it under a
     * name that says what it is — see `CrossProfileReadRegistry`.
     */
    @Query("SELECT * FROM task_reminders ORDER BY fire_at ASC")
    fun watchAllProfiles(): Flow<List<TaskReminderEntity>>

    @Query("SELECT * FROM task_reminders WHERE task_id = :taskId AND user_id = :userId ORDER BY fire_at ASC")
    fun watchByTask(
        taskId: String,
        userId: String,
    ): Flow<List<TaskReminderEntity>>

    @Query("SELECT * FROM task_reminders WHERE fire_at <= :now AND user_id = :userId ORDER BY fire_at ASC")
    fun getDueBefore(
        now: Long,
        userId: String,
    ): Flow<List<TaskReminderEntity>>

    @Query(
        "SELECT * FROM task_reminders WHERE fire_at <= :now AND user_id = :userId ORDER BY fire_at DESC LIMIT :limit",
    )
    fun getRecentDueBefore(
        now: Long,
        userId: String,
        limit: Int,
    ): Flow<List<TaskReminderEntity>>

    @Upsert
    suspend fun upsert(reminder: TaskReminderEntity)

    @Query("DELETE FROM task_reminders WHERE id = :id AND user_id = :userId")
    suspend fun delete(
        id: String,
        userId: String,
    )

    @Query("DELETE FROM task_reminders WHERE task_id = :taskId AND user_id = :userId")
    suspend fun deleteByTask(
        taskId: String,
        userId: String,
    )

    @Query("SELECT * FROM task_reminders WHERE id = :id AND user_id = :userId")
    suspend fun getById(
        id: String,
        userId: String,
    ): TaskReminderEntity?

    @Query("SELECT * FROM task_reminders WHERE id = :id AND user_id = :userId")
    fun watchByIdForUser(
        id: String,
        userId: String,
    ): Flow<TaskReminderEntity?>

    @Query("SELECT DISTINCT task_id FROM task_reminders WHERE recurring_pattern IS NOT NULL AND user_id = :userId")
    fun watchRecurringTaskIds(userId: String): Flow<List<String>>

    @Query(
        "UPDATE task_reminders SET last_fired_at = :lastFiredAt, updated_at = :updatedAt WHERE id = :id AND user_id = :userId",
    )
    suspend fun setLastFiredAt(
        id: String,
        userId: String,
        lastFiredAt: Long,
        updatedAt: Long,
    )

    /** Full-table export — all reminders for a user, including expired ones. */
    @Query("SELECT * FROM task_reminders WHERE user_id = :userId")
    suspend fun listAllForUser(userId: String): List<TaskReminderEntity>

    /**
     * Hard-deletes every task reminder of [userId].
     *
     * A reminder outlives the task it belongs to — the row is not removed when the
     * task is, so a sweep that only follows the tasks leaves the reminders behind.
     */
    @Query("DELETE FROM task_reminders WHERE user_id = :userId")
    suspend fun deleteAllForUser(userId: String): Int
}

// The profile reset needs a bulk delete from this DAO, and the DAO was already at
// the limit. Same call as OwnerEraseDao: the rule counts a cohesive DAO's reads
// and writes, and a wipe that must reach the trashed rows needs one more.
@Suppress("TooManyFunctions")
@Dao
interface ProjectReminderDao {
    @Query("SELECT * FROM project_reminders WHERE user_id = :userId ORDER BY fire_at ASC")
    fun watchAll(userId: String): Flow<List<ProjectReminderEntity>>

    @Query("SELECT * FROM project_reminders WHERE project_id = :projectId AND user_id = :userId ORDER BY fire_at ASC")
    fun watchByProject(
        projectId: String,
        userId: String,
    ): Flow<List<ProjectReminderEntity>>

    @Query("SELECT * FROM project_reminders WHERE fire_at <= :now AND user_id = :userId ORDER BY fire_at ASC")
    fun getDueBefore(
        now: Long,
        userId: String,
    ): Flow<List<ProjectReminderEntity>>

    @Query(
        "SELECT * FROM project_reminders WHERE fire_at <= :now AND user_id = :userId ORDER BY fire_at DESC LIMIT :limit",
    )
    fun getRecentDueBefore(
        now: Long,
        userId: String,
        limit: Int,
    ): Flow<List<ProjectReminderEntity>>

    @Upsert
    suspend fun upsert(reminder: ProjectReminderEntity)

    @Query("DELETE FROM project_reminders WHERE id = :id AND user_id = :userId")
    suspend fun delete(
        id: String,
        userId: String,
    )

    @Query("DELETE FROM project_reminders WHERE project_id = :projectId AND user_id = :userId")
    suspend fun deleteByProject(
        projectId: String,
        userId: String,
    )

    @Query("SELECT * FROM project_reminders WHERE id = :id AND user_id = :userId")
    suspend fun getById(
        id: String,
        userId: String,
    ): ProjectReminderEntity?

    @Query("SELECT * FROM project_reminders WHERE id = :id AND user_id = :userId")
    fun watchByIdForUser(
        id: String,
        userId: String,
    ): Flow<ProjectReminderEntity?>

    @Query(
        "UPDATE project_reminders SET last_fired_at = :lastFiredAt, updated_at = :updatedAt WHERE id = :id AND user_id = :userId",
    )
    suspend fun setLastFiredAt(
        id: String,
        userId: String,
        lastFiredAt: Long,
        updatedAt: Long,
    )

    /** Full-table export — all project reminders for a user. */
    @Query("SELECT * FROM project_reminders WHERE user_id = :userId")
    suspend fun listAllForUser(userId: String): List<ProjectReminderEntity>

    /**
     * Hard-deletes every project reminder of [userId].
     *
     * A project reminder outlives the project it belongs to, so a sweep that only
     * follows the projects leaves the reminders behind.
     */
    @Query("DELETE FROM project_reminders WHERE user_id = :userId")
    suspend fun deleteAllForUser(userId: String): Int
}

@Dao
interface ChecklistDao {
    /**
     * Reads every item on [taskId], whoever owns the task.
     *
     * @deprecated Use [watchByTaskForUser]. Kept for the two tests that assert on the raw
     *   table; production reads must be scoped or they can return another profile's rows.
     */
    @Query("SELECT * FROM checklist_items WHERE task_id = :taskId ORDER BY sort_order ASC")
    fun watchByTask(taskId: String): Flow<List<ChecklistItemEntity>>

    @Query(
        """
        SELECT * FROM checklist_items
        WHERE task_id = :taskId
          AND task_id IN (SELECT id FROM tasks WHERE user_id = :userId)
        ORDER BY sort_order ASC
        """,
    )
    fun watchByTaskForUser(
        taskId: String,
        userId: String,
    ): Flow<List<ChecklistItemEntity>>

    @Upsert
    suspend fun upsert(item: ChecklistItemEntity)

    /**
     * Toggles the completion status of a checklist item, scoped to the user.
     *
     * Writes `checked_by` (the actor), `checked_at` (epoch millis), and increments
     * `row_version` on every toggle. Uses a targeted UPDATE rather than
     * read-reconstruct-write to preserve any additional columns.
     *
     * @return the number of rows updated (0 if the item was not found or already had
     * the target state).
     */
    @Query(
        """
        UPDATE checklist_items
        SET is_completed = :isCompleted,
            updated_at = :updatedAt,
            checked_by = :actor,
            checked_at = :checkedAt,
            row_version = row_version + 1
        WHERE id = :itemId
          AND task_id IN (SELECT id FROM tasks WHERE user_id = :userId)
        """,
    )
    suspend fun toggleItem(
        itemId: String,
        isCompleted: Boolean,
        updatedAt: Long,
        checkedAt: Long,
        actor: String,
        userId: String,
    ): Int

    @Query(
        """
        UPDATE checklist_items
        SET is_completed = :isCompleted, updated_at = :updatedAt
        WHERE id = :itemId
          AND task_id IN (SELECT id FROM tasks WHERE user_id = :userId)
        """,
    )
    suspend fun updateCompletionStatus(
        itemId: String,
        isCompleted: Boolean,
        updatedAt: Long,
        userId: String,
    ): Int

    @Query(
        """
        DELETE FROM checklist_items
        WHERE id = :id
        AND task_id IN (SELECT id FROM tasks WHERE user_id = :userId)
        """,
    )
    suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int

    @Query(
        """
        DELETE FROM checklist_items
        WHERE task_id = :taskId
        AND EXISTS (SELECT 1 FROM tasks WHERE id = :taskId AND user_id = :userId)
        """,
    )
    suspend fun deleteByTaskForUser(
        taskId: String,
        userId: String,
    ): Int

    /**
     * Renumbers the task's items to the given order, in one transaction.
     *
     * The read is `ORDER BY sort_order`, so the order *is* the numbers: a
     * renumber that landed halfway would leave two rows claiming one position,
     * and the tie is broken by rowid, which SQLite does not promise. One
     * transaction is therefore what makes the reorder a fact rather than a
     * guess.
     *
     * Ids that do not belong to [taskId] are ignored by the update, so a stale
     * list from another screen cannot renumber this task's rows.
     */
    @Transaction
    suspend fun reorderForUser(
        taskId: String,
        orderedIds: List<String>,
        updatedAt: Long,
        userId: String,
    ) {
        orderedIds.forEachIndexed { index, id ->
            updateSortOrderForUser(
                itemId = id,
                taskId = taskId,
                sortOrder = index,
                updatedAt = updatedAt,
                userId = userId,
            )
        }
    }

    /** One row of [reorderForUser]; scoped through the owning task's user. */
    @Query(
        """
        UPDATE checklist_items
        SET sort_order = :sortOrder, updated_at = :updatedAt
        WHERE id = :itemId
          AND task_id = :taskId
          AND task_id IN (SELECT id FROM tasks WHERE user_id = :userId)
        """,
    )
    suspend fun updateSortOrderForUser(
        itemId: String,
        taskId: String,
        sortOrder: Int,
        updatedAt: Long,
        userId: String,
    ): Int

    /** Full-table export — all checklist items for all tasks owned by a user. */
    @Query("SELECT * FROM checklist_items WHERE task_id IN (SELECT id FROM tasks WHERE user_id = :userId)")
    suspend fun listAllForUser(userId: String): List<ChecklistItemEntity>
}

@Dao
interface LlmUsageDao {
    @Upsert
    suspend fun upsert(entity: LlmUsageEntity)

    @Query("SELECT * FROM llm_usage WHERE profile_id = :profileId ORDER BY created_at DESC LIMIT :limit")
    fun observeRecent(
        profileId: String,
        limit: Int,
    ): Flow<List<LlmUsageEntity>>

    @Query(
        """
        SELECT date(created_at / 1000, 'unixepoch') as date,
               SUM(total_tokens) as totalTokens,
               SUM(cost_usd_micros) as totalCostMicros,
               COUNT(*) as callCount
        FROM llm_usage
        WHERE profile_id = :profileId
          AND created_at >= :sinceEpochMs
        GROUP BY date(created_at / 1000, 'unixepoch')
        ORDER BY date DESC
    """,
    )
    fun observeByDay(
        profileId: String,
        sinceEpochMs: Long,
    ): Flow<List<DailyUsageRow>>

    @Query(
        """
        SELECT tool_name as toolName,
               SUM(total_tokens) as totalTokens,
               SUM(cost_usd_micros) as totalCostMicros,
               COUNT(*) as callCount
        FROM llm_usage
        WHERE profile_id = :profileId
        GROUP BY tool_name
        ORDER BY SUM(total_tokens) DESC
    """,
    )
    fun observeByTool(profileId: String): Flow<List<ToolUsageRow>>

    @Query(
        """
        SELECT model_id as modelId,
               SUM(total_tokens) as totalTokens,
               SUM(cost_usd_micros) as totalCostMicros,
               COUNT(*) as callCount
        FROM llm_usage
        WHERE profile_id = :profileId
        GROUP BY model_id
        ORDER BY SUM(total_tokens) DESC
    """,
    )
    fun observeByModel(profileId: String): Flow<List<ModelUsageRow>>

    @Query("DELETE FROM llm_usage WHERE created_at < :cutoffEpochMs")
    suspend fun pruneOlderThan(cutoffEpochMs: Long)
}

/** Row type returned by observeByDay */
data class DailyUsageRow(val date: String, val totalTokens: Long, val totalCostMicros: Long?, val callCount: Long)

/** Row type returned by observeByTool */
data class ToolUsageRow(val toolName: String, val totalTokens: Long, val totalCostMicros: Long?, val callCount: Long)

/** Row type returned by observeByModel */
data class ModelUsageRow(val modelId: String, val totalTokens: Long, val totalCostMicros: Long?, val callCount: Long)

// ─── Profile DAO ───────────────────────────────────────────────────────────────

@Dao
@Suppress("TooManyFunctions")
interface ProfileDao : SyncLifetimeQueries {
    @Query("SELECT * FROM profiles ORDER BY created_at ASC")
    fun all(): Flow<List<ProfileEntity>>

    @Query("SELECT * FROM profiles WHERE id = :id")
    suspend fun getById(id: String): ProfileEntity?

    @Query("SELECT * FROM profiles WHERE is_default = 1 LIMIT 1")
    suspend fun getDefault(): ProfileEntity?

    @Query("SELECT name FROM profiles")
    suspend fun allNames(): List<String>

    /**
     * Case-insensitive lookup by name. Used by [DebugSeedActivity][com.singularity.todo.debug.DebugSeedActivity]
     * to resolve `profile=<name>` deep-link parameters before seeding other entities.
     */
    @Query("SELECT * FROM profiles WHERE lower(name) = lower(:name) LIMIT 1")
    suspend fun findByName(name: String): ProfileEntity?

    @Upsert
    suspend fun upsertProfileRow(profile: ProfileEntity)

    @Query(
        "INSERT OR IGNORE INTO profile_incarnations(profile_id, token, legacy_cursor_allowed) " +
            "VALUES(:id, lower(hex(randomblob(16))), 0)",
    )
    suspend fun createIncarnation(id: String)

    @Transaction
    suspend fun upsert(profile: ProfileEntity) {
        upsertProfileRow(profile)
        createIncarnation(profile.id)
    }

    @Transaction
    suspend fun upsertInbound(
        ownerId: String,
        profile: ProfileEntity,
    ): Boolean {
        if (!acceptsInbound(SyncScope.account(ownerId))) return false
        upsert(profile)
        return true
    }

    @Query(
        "SELECT COUNT(*) FROM sync_dead_letter WHERE owner_id = :ownerId AND profile_id = :profileId AND patch_id NOT LIKE 'pull:%'",
    )
    suspend fun countOutboundShelf(
        ownerId: String,
        profileId: String,
    ): Int

    @Query("DELETE FROM sync_state WHERE owner_id = :ownerId AND profile_id = :profileId")
    suspend fun deleteScopedCursor(
        ownerId: String,
        profileId: String,
    )

    @Query("DELETE FROM sync_shadow WHERE owner_id = :ownerId AND profile_id = :profileId")
    suspend fun deleteScopedShadow(
        ownerId: String,
        profileId: String,
    )

    @Query("DELETE FROM sync_dead_letter WHERE owner_id = :ownerId AND profile_id = :profileId")
    suspend fun deleteScopedShelf(
        ownerId: String,
        profileId: String,
    )

    /**
     * Drops the queued patches of one profile of one account.
     *
     * The queue is per scope: a patch is pushed under the scope it was queued
     * for, and the push takes the rows of the **active** profile only. So the rows
     * of a deleted profile are rows nobody will ever push again — they belong to
     * a namespace that no longer exists. Leaving them behind is not a harmless
     * leftover: the pending snapshot reads the whole owner's queue, so a stranded
     * row keeps the account reporting pending work that can never be sent, and the
     * user is shown a stuck state that no amount of syncing can resolve.
     *
     * Scoped by both halves of the key, like every other read and write of this
     * queue: the profile id alone names nothing, since two accounts may hold the
     * same profile id.
     */
    @Query("DELETE FROM sync_outbox WHERE owner_id = :ownerId AND profile_id = :profileId")
    suspend fun deleteScopedQueue(
        ownerId: String,
        profileId: String,
    )

    /**
     * Ends the sync history of one profile of one account.
     *
     * Everything the profile's scope accumulated in the sync engine goes with it:
     * the cursor, the shadows, the shelf rows and the queue. The rows of a scope
     * that no longer exists cannot be written to, cannot be pushed and cannot be
     * read — keeping them is keeping debris of a namespace that is gone, and the
     * pending snapshot counts the queue, so the debris is what the user sees.
     *
     * One transaction, so the profile cannot be half erased: a scope that keeps
     * its cursor without its profile is exactly the state a pull must not find.
     */
    @Transaction
    suspend fun eraseSyncHistory(
        ownerId: String,
        profileId: String,
    ) {
        deleteScopedCursor(ownerId, profileId)
        deleteScopedShadow(ownerId, profileId)
        deleteScopedShelf(ownerId, profileId)
        deleteScopedQueue(ownerId, profileId)
    }

    @Query("DELETE FROM profiles WHERE id = :id")
    suspend fun deleteById(id: String)

    /**
     * Hard-deletes one profile row of [userId].
     *
     * The scoped counterpart of [deleteById]: a change in a backup that says a
     * profile is gone says **which** profile, and the restore may only take out
     * what belongs to the account it is restoring.
     *
     * A profile with a NULL `user_id` belongs to nobody — see [listOwnedBy] — so
     * nobody's restore takes it.
     *
     * @return the number of rows removed.
     */
    @Query("DELETE FROM profiles WHERE id = :id AND (user_id = :userId OR user_id IS NULL)")
    suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int

    @Query("SELECT COUNT(*) FROM profiles")
    suspend fun count(): Int

    /**
     * Profiles owned by [userId], oldest first.
     *
     * The read half of an owner-scoped erase. It is a separate call from the deletes on
     * purpose: resolution is reversible and deletable is not, so the ids are resolved,
     * checked, and only then acted on.
     *
     * Profiles with a NULL `user_id` are excluded — they belong to nobody, so nobody's
     * erase takes them. See `Migration38To39` for why that state is normal rather than
     * a gap to be filled in.
     */
    @Query("SELECT * FROM profiles WHERE user_id = :userId ORDER BY created_at ASC")
    suspend fun listOwnedBy(userId: String): List<ProfileEntity>

    /**
     * Claims every unowned profile for [userId].
     *
     * Used when an account signs in over data created before it existed: the rows are
     * the user's, and the profile they live in has no owner yet. Claims NULL-owner rows
     * only — a profile already owned by someone else is never taken, so this cannot
     * reassign an account's profile to whoever signs in next.
     */
    @Query("UPDATE profiles SET user_id = :userId WHERE user_id IS NULL")
    suspend fun claimUnowned(userId: String): Int

    /** Full-table export — all profiles. */
    @Query("SELECT * FROM profiles")
    suspend fun listAll(): List<ProfileEntity>
}

// ─── Tag Group DAO ─────────────────────────────────────────────────────────────

@Dao
interface TagGroupDao {
    @Query("SELECT * FROM tag_groups WHERE user_id = :userId ORDER BY name ASC")
    fun watchAll(userId: String): Flow<List<TagGroupEntity>>

    @Query("SELECT * FROM tag_groups WHERE id = :id")
    fun watchById(id: String): Flow<TagGroupEntity?>

    @Query("SELECT * FROM tag_groups WHERE id = :id AND user_id = :userId")
    fun watchByIdForUser(
        id: String,
        userId: String,
    ): Flow<TagGroupEntity?>

    @Query("SELECT * FROM tag_groups WHERE id = :id AND user_id = :userId")
    suspend fun getByIdForUser(
        id: String,
        userId: String,
    ): TagGroupEntity?

    @Upsert
    suspend fun upsert(entity: TagGroupEntity)

    @Query("UPDATE tag_groups SET deleted_at = :ts, updated_at = :ts WHERE id = :id AND user_id = :userId")
    suspend fun softDeleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int

    /** Full-table export — all tag groups for a user, including soft-deleted ones. */
    @Query("SELECT * FROM tag_groups WHERE user_id = :userId")
    suspend fun listAllForUser(userId: String): List<TagGroupEntity>

    /**
     * Hard-deletes every tag group of [userId] — trashed rows included.
     *
     * `watchAll` reports the live groups only, so a sweep built on it leaves the
     * trashed ones behind.
     */
    @Query("DELETE FROM tag_groups WHERE user_id = :userId")
    suspend fun deleteAllForUser(userId: String): Int

    /**
     * Hard-deletes one tag group row of [userId].
     *
     * The single-row counterpart of [deleteAllForUser]: a change in a backup that
     * says a group is gone says **which** group, and a statement that cannot be
     * aimed at one row would take the rest of the profile with it.
     *
     * @return the number of rows removed.
     */
    @Query("DELETE FROM tag_groups WHERE id = :id AND user_id = :userId")
    suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int
}

// ─── Project ↔ Tag Group Join DAO ─────────────────────────────────────────────

/**
 * DAO for the [ProjectInheritedTagGroupCrossRef] join table.
 * Stores which tag groups a project inherits tags from.
 */
@Dao
interface ProjectInheritedTagGroupDao {
    /**
     * Returns all tag group IDs inherited by a project, scoped to its owner.
     */
    @Query(
        """
        SELECT tag_group_id FROM project_tag_groups
        WHERE project_id = :projectId
        AND project_id IN (SELECT id FROM projects WHERE user_id = :userId)
        """,
    )
    fun watchByProject(
        projectId: String,
        userId: String,
    ): Flow<List<String>>

    /**
     * The one-shot counterpart of [watchByProject], for callers that need the set
     * to *build* something rather than to display it.
     *
     * `watchByProject` returns a Flow, and a Flow cannot be consumed inside the
     * `unitOfWork.write { }` that produced the change — collecting there would
     * suspend a transaction open on the same database. The push path needs the
     * value now: it is about to serialise the project into a patch, and a patch
     * built without this set says the project inherits nothing.
     */
    @Query(
        """
        SELECT tag_group_id FROM project_tag_groups
        WHERE project_id = :projectId
        AND project_id IN (SELECT id FROM projects WHERE user_id = :userId)
        """,
    )
    suspend fun getByProject(
        projectId: String,
        userId: String,
    ): List<String>

    /**
     * Replaces the entire set of inherited tag groups for a project.
     * Scoped to the owner; returns the number of rows removed.
     */
    @Query(
        """
        DELETE FROM project_tag_groups
        WHERE project_id = :projectId
        AND project_id IN (SELECT id FROM projects WHERE user_id = :userId)
        """,
    )
    suspend fun deleteAllForUser(
        projectId: String,
        userId: String,
    ): Int

    /**
     * Removes the inherited tag groups of *every* project owned by [userId].
     *
     * The counterpart of [deleteAllForUser] for the whole profile rather than
     * for one project: the rows carry no owner column, so the projects they
     * belong to can be deleted without taking them along.
     *
     * @return the number of rows removed.
     */
    @Query(
        """
        DELETE FROM project_tag_groups
        WHERE project_id IN (SELECT id FROM projects WHERE user_id = :userId)
        """,
    )
    suspend fun deleteAllForUserProjects(userId: String): Int

    /**
     * Removes one inheritance row: the link between a project and a tag group.
     *
     * The single-row counterpart of [deleteAllForUser]: a change in a backup that
     * says the link is gone says **which** pair, and a statement that cannot be
     * aimed at one row would take the project's other links with it.
     *
     * @return the number of rows removed.
     */
    @Query(
        """
        DELETE FROM project_tag_groups
        WHERE project_id = :projectId AND tag_group_id = :tagGroupId
        AND project_id IN (SELECT id FROM projects WHERE user_id = :userId)
        """,
    )
    suspend fun delete(
        projectId: String,
        tagGroupId: String,
        userId: String,
    ): Int

    /**
     * Inserts one inheritance row, scoped to the owning project.
     *
     * Returns `Unit` because Room only permits `Unit`/`Long` from INSERT queries
     * and reports `-1` for a rejected one; the `EXISTS` clause is the enforcement.
     * The caller validates up-front that the project is owned, and reports the
     * failure itself when nothing was written.
     */
    @Query(
        """
        INSERT OR REPLACE INTO project_tag_groups (project_id, tag_group_id)
        SELECT :projectId, :tagGroupId
        WHERE EXISTS (SELECT 1 FROM projects WHERE id = :projectId AND user_id = :userId)
        """,
    )
    suspend fun insertForUser(
        projectId: String,
        tagGroupId: String,
        userId: String,
    )

    /**
     * Whether [projectId] exists and belongs to [userId].
     * Whether [projectId] exists and belongs to [userId].
     *
     * Lives here rather than in the repository so callers do not have to take a
     * dependency on [ProjectDao] purely to assert ownership of a project they are
     * only touching through this join table.
     */
    @Query("SELECT EXISTS(SELECT 1 FROM projects WHERE id = :projectId AND user_id = :userId)")
    suspend fun isProjectOwnedBy(
        projectId: String,
        userId: String,
    ): Boolean

    /**
     * Drops every inheritance row for a tag group being deleted, across all of
     * [userId]'s projects. Scoped through `projects.user_id` because the join table
     * itself carries no owner column.
     *
     * Without this the group id stays in `project_tag_groups` after the group is
     * soft-deleted, and [watchByProject] keeps returning it — the project then
     * resolves tags from a group the user deleted.
     */
    @Query(
        """
        DELETE FROM project_tag_groups
        WHERE tag_group_id = :tagGroupId
        AND project_id IN (SELECT id FROM projects WHERE user_id = :userId)
        """,
    )
    suspend fun deleteByGroupForUser(
        tagGroupId: String,
        userId: String,
    ): Int

    /** Full-table export — all project↔tag-group associations for a user's projects. */
    @Query(
        """
        SELECT * FROM project_tag_groups
        WHERE project_id IN (SELECT id FROM projects WHERE user_id = :userId)
        """,
    )
    suspend fun listAllForUser(userId: String): List<ProjectInheritedTagGroupCrossRef>

    /**
     * Unscoped upsert for the backup-restore path.
     * The join table carries no `user_id`; the owning project scopes the write.
     *
     * The conflict strategy is REPLACE, and the row is the reason why that is
     * safe: the row carries nothing but the two ends of the link, so a row that
     * is already there and a row that replaces it are the same row. A plain
     * insert of a row that is already there is an error instead - and a
     * restore whose base and whose change both carry the same link row would
     * fail on the second payload, over a row it had already written.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(ref: ProjectInheritedTagGroupCrossRef)
}
