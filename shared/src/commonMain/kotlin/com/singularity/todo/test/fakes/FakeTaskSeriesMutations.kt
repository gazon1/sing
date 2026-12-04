package com.singularity.todo.test.fakes

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesDecisions
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesShape
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import kotlin.time.Clock

/**
 * The multi-row task mutations the fake task repository makes inside its write.
 *
 * The production repository reads the rows it writes in one transaction, so a
 * decision about a series is made on the series as it stands now. This class
 * holds those decisions; the repository holds the write around them.
 *
 * It lives in its own class because [FakeTaskRepository] has grown past the size
 * a class may hold.
 */
internal class FakeTaskSeriesMutations(
    private val store: InMemoryStore<Task>,
    private val seriesWrites: FakeTaskSeriesWrites,
    private val currentUserId: suspend () -> UserId,
    private val clock: Clock,
) {
    /**
     * The start of a recurring series: a row that stands alone becomes the first
     * member of a new series and carries the rule the series repeats by.
     *
     * The same refusal the production repository makes: a row that already
     * carries a series id is another writer's series, and the refusal is the
     * write — two series around one row are two stories about one piece of work.
     */
    suspend fun startRecurringSeries(
        taskId: TaskId,
        seriesId: TaskSeriesId,
        rule: RecurrenceSpec,
    ): Task {
        val uid = currentUserId()
        val current =
            store[taskId.value]?.takeIf { it.userId == uid }
                ?: throw AppError.NotFound("Task $taskId not found", code = "task.not_found")
        val held = current.seriesId
        if (held != null) {
            throw IllegalStateException(
                "Task ${taskId.value} is already in a series: ${held.value}",
            )
        }
        val started =
            current.copy(
                seriesId = seriesId,
                recurrence = rule,
                updatedAt = clock.now(),
            )
        TaskSeriesShape.requireRuleLivesInSeries(started)
        store.upsert(started)
        seriesWrites.realign(started)
        return started
    }

    /**
     * The adoption of a legacy repeating row into a series.
     *
     * The row is read and written in one critical section, and the work that
     * follows the adoption — the materialisation of the window — runs in it too.
     * A failure in that work leaves the row without a series id, the way the
     * failed transaction leaves it in production.
     *
     * A row that already carries a series id is another writer's work: it is not
     * adopted twice, and the work that follows the adoption does not run for it.
     */
    suspend fun adoptIntoSeries(
        taskId: TaskId,
        seriesId: TaskSeriesId,
        then: suspend (Task) -> Unit,
    ): Task {
        val uid = currentUserId()
        val current =
            store[taskId.value]?.takeIf { it.userId == uid }
                ?: throw AppError.NotFound("Task $taskId not found", code = "task.not_found")
        if (current.seriesId != null) return current
        val adopted = current.copy(seriesId = seriesId)
        TaskSeriesShape.requireRuleLivesInSeries(adopted)
        store.upsert(adopted)
        seriesWrites.realign(adopted)
        // The callback runs inside the write, the way production runs it in the
        // same transaction: a write it makes is a savepoint of this one.
        insideTheWrite { then(adopted) }
        return adopted
    }

    /**
     * The detach: the row and the members of its series are read and written in
     * one critical section, so the decision is made on the series as it stands now.
     */
    suspend fun detachFromSeries(
        taskId: TaskId,
        decide: (task: Task, members: List<Task>) -> List<Task>,
    ): Task {
        val uid = currentUserId()
        val task =
            store[taskId.value]?.takeIf { it.userId == uid }
                ?: throw AppError.NotFound("Task $taskId not found", code = "task.not_found")
        val members = task.seriesId?.let { seriesWrites.members(it) }.orEmpty()
        val rows = decide(task, members)
        // The same bound rules the production repository holds the decision to:
        // a fake that accepted a decision the production code refuses would
        // let a faulty rule pass here and fail there.
        TaskSeriesDecisions.requireDetachDecision(task, members, rows)
        val written =
            rows.map { row ->
                // The row has to be there already, and it has to belong to this user:
                // production refuses to write a row that is not in the database, and a
                // fake that invented one would let a faulty decision pass here and
                // fail there.
                store[row.id.value]?.takeIf { it.userId == uid }
                    ?: throw IllegalArgumentException("Task not found or not owned: ${row.id.value}")
                // The row that is written has to belong to this user as well. The
                // check above is about the row in the store; this one is about the row
                // the decision hands over — and production refuses that one too
                // (`assertCanWrite` looks at the row being written, not at the row
                // that is stored). A decision that hands over a row owned by
                // somebody else would pass here and fail there.
                requireOwnedByCurrentUser(row, uid)
                TaskSeriesShape.requireRuleLivesInSeries(row)
                // The row is stamped with the current user, the way production
                // stamps it: an anonymous row that is written becomes the current
                // user's row.
                val stamped = row.copy(userId = uid)
                store.upsert(stamped)
                seriesWrites.realign(stamped)
                stamped
            }
        // The answer is the row that was written, as production answers it.
        return written.firstOrNull { it.id == taskId } ?: task
    }

    /**
     * The planned detach: the rows that leave the series as the materialisation
     * decides it — the row that falls out of the window and the row the
     * ceiling rotates out.
     *
     * The same rule the production repository holds the detach to: the rows are
     * read in the store, the write is derived from the row the store holds, and
     * a row that is not in the series is refused.
     *
     * @param seriesId the series the rows leave.
     * @param rowIds the rows that leave it.
     * @return the rows as they stand after the detach.
     */
    suspend fun detachRowsFromSeries(
        seriesId: TaskSeriesId,
        rowIds: List<TaskId>,
    ): List<Task> {
        val uid = currentUserId()
        val rows =
            rowIds.map { id ->
                store[id.value]?.takeIf { it.userId == uid }
                    ?: throw AppError.NotFound("Task $id not found", code = "task.not_found")
            }
        return rows.map { row ->
            // The row is written as the store holds it, with the membership and
            // the rule gone — the detach changes where the row belongs, not
            // what it is.
            val detached = row.copy(seriesId = null, recurrence = null)
            TaskSeriesDecisions.requirePlannedDetach(seriesId, row, detached)
            store.upsert(detached)
            detached
        }
    }

    /**
     * The merge: both series are read and written in one critical section, so
     * the join is made on the series as they stand now.
     */
    suspend fun mergeSeries(
        seriesId: TaskSeriesId,
        otherSeriesId: TaskSeriesId,
        decide: (members: List<Task>, others: List<Task>) -> List<Task>,
    ): List<Task> {
        val members = seriesWrites.members(seriesId)
        val others = seriesWrites.members(otherSeriesId)
        val rows = decide(members, others)
        // The same bound rules the production repository holds the decision
        // to: the answer is the union of the two series, once each.
        TaskSeriesDecisions.requireMergeDecision(seriesId, members, others, rows)
        // The same source the production writer is handed: the destination's, chosen
        // from the destination series, not re-derived from the merged batch.
        return seriesWrites.writeBatch(rows, workSource = TaskSeriesShape.sourceOf(members))
    }
}
