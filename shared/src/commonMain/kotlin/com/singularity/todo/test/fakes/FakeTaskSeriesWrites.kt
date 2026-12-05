package com.singularity.todo.test.fakes

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.data.normalizedDescription
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesDecisions
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesInvariants
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesShape
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.model.TaskSharedField
import kotlin.time.Clock

/**
 * The series decisions the fake task repository makes inside its write.
 *
 * The production repository reads the members of a series, writes them and
 * repairs the members that disagree with the row it wrote — all inside the one
 * transaction. A fake that skipped any of that would answer "do the members of
 * this series agree?" differently from the real thing, and a test asserting
 * that they agree would prove nothing.
 *
 * It lives in its own class because [FakeTaskRepository] has grown past the
 * size a class may hold, and because these decisions are about a series, not
 * about the repository as a whole.
 */
internal class FakeTaskSeriesWrites(
    private val store: InMemoryStore<Task>,
    private val writeBoundary: FakeWriteBoundary,
    private val currentUserId: suspend () -> UserId,
    private val clock: Clock,
) {
    /**
     * The members of a series as the store holds them.
     *
     * A plain read, not a flow: this one can be made inside a write, and the
     * production repository reads the members of a series the same way.
     */
    suspend fun members(seriesId: TaskSeriesId): List<Task> {
        val uid = currentUserId()
        return store
            .values()
            .filter { it.userId == uid && it.seriesId == seriesId }
            .sortedBy { it.dueDate }
    }

    /**
     * Writes a batch of members as one series write.
     *
     * The batch is aligned to one series id, every member is checked against
     * the rule it carries, and the members that disagree with the row that was
     * written take its shared fields.
     *
     * @param workSource the row whose shared fields the batch must carry — the
     *   same parameter the production writer takes, and for the same reason: a
     *   merge chose its source from the destination series alone, so re-deriving
     *   it from the merged batch would let a joined row become the work. A fake
     *   without the parameter would answer a merge differently from production.
     */
    suspend fun writeBatch(
        tasks: List<Task>,
        workSource: Task? = null,
    ): List<Task> {
        val uid = currentUserId()
        require(TaskSeriesShape.isOneSeriesOrStandalone(tasks)) {
            "A series write carries more than one series id: ${tasks.map { it.seriesId }}"
        }
        val aligned =
            if (workSource != null) {
                // A source is only meaningful for a real series, and it has to be a
                // row of the batch: `isOneSeries` answers true for a batch that
                // carries no series id at all, so it alone would let a caller align
                // unrelated standalone tasks to one of them.
                val seriesId =
                    TaskSeriesShape.seriesIdOf(tasks)
                        ?: throw IllegalArgumentException("A work source was given for a batch that is not a series")
                // Membership is established against the store, not against the
                // `seriesId` a caller put on the object: a caller can copy any row and
                // give it this series' id, and the fake must refuse what production
                // refuses. Two answers are accepted, as production accepts them: a row
                // the store already holds in this series — an occurrence-only edit
                // answers with one row and is aligned to a member it did not name — and
                // a row of the batch itself.
                require(
                    holdsInSeries(seriesId, workSource) ||
                        tasks.any { it.id == workSource.id },
                ) {
                    "The work source ${workSource.id} is not a row of series $seriesId"
                }
                TaskSeriesInvariants.alignedTo(tasks, workSource)
            } else {
                TaskSeriesShape.alignedIfOneSeries(tasks)
            }
        val written =
            aligned.map { item ->
                store[item.id.value]?.takeIf { it.userId == uid }
                    ?: throw IllegalArgumentException("Task not found or not owned: ${item.id.value}")
                // The row that is written has to belong to this user as well. The
                // check above is about the row in the store; this one is about the
                // row the batch hands over — and production refuses that one too
                // (`assertCanWrite` looks at the row being written, not at the row
                // that is stored). A batch that hands over a row owned by somebody
                // else would pass here and fail there.
                requireOwnedByCurrentUser(item, uid)
                TaskSeriesShape.requireRuleLivesInSeries(item)
                // The row is stamped with the current user, the way production
                // stamps it: an anonymous row that is written becomes the current
                // user's row. The description pair is made consistent as well —
                // `writeSeriesBatch` answers `toUpdate.normalizedDescription()`,
                // and a writer that only knows the plain text leaves a stale HTML
                // behind, so a caller reading the answer would get a pair the
                // database does not hold.
                val stamped = item.copy(userId = uid).normalizedDescription()
                store.upsert(stamped)
                stamped
            }
        // The repair and the answer read the *stamped* rows, as production does:
        // `writeSeriesBatch` returns the rows it wrote, not the rows it was handed.
        written.firstOrNull()?.let { realign(it) }
        return written
    }

    /** Whether the store holds [member] in [seriesId] — the fake's membership check. */
    private suspend fun holdsInSeries(
        seriesId: TaskSeriesId,
        member: Task,
    ): Boolean {
        val uid = currentUserId()
        return store
            .values()
            .any { it.userId == uid && it.seriesId == seriesId && it.id == member.id }
    }

    /**
     * The repair around a series write: the members that disagree with the row
     * that was written take its shared fields.
     *
     * Production does this in the repository, so a fake that skipped it would
     * answer "do the members of this series agree?" differently from the real
     * thing — and a test asserting that they agree would prove nothing.
     */
    suspend fun realign(
        source: Task,
        tagsClaimed: Boolean = true,
    ) {
        val seriesId = source.seriesId ?: return
        val uid = currentUserId()
        val members =
            store
                .values()
                .filter { it.userId == uid && it.seriesId == seriesId && it.id != source.id }
        if (members.isEmpty()) return
        val fields: Collection<TaskSharedField> =
            if (tagsClaimed) {
                TaskSharedField.entries
            } else {
                TaskSharedField.entries - TaskSharedField.Tags
            }
        TaskSeriesInvariants.membersToRealign(members, source, fields).forEach { store.upsert(it) }
    }

    /**
     * Creates the members of a series as one write.
     *
     * The same refusals the production repository makes: a batch that claims to
     * be one series and carries two ids is two stories in one write, and the
     * members are aligned to the first id before they are written.
     */
    suspend fun createSeries(tasks: List<Task>): List<Task> =
        writeBoundary.write {
            require(TaskSeriesShape.isOneSeriesOrStandalone(tasks)) {
                "A series is written with one series id, not several: ${tasks.map { it.seriesId }}"
            }
            val uid = currentUserId()
            val aligned = TaskSeriesShape.alignedIfOneSeries(tasks)
            aligned.map { item ->
                TaskSeriesShape.requireRuleLivesInSeries(item)
                requireOwnedByCurrentUser(item, uid)
                // `TaskRepositoryImpl.createSeries` stamps every member with the
                // current user and answers with the stamped rows; the fake kept
                // the caller's id, which turns an anonymous member into a row no
                // scoped read can find.
                val written = item.copy(userId = uid)
                store.upsert(written)
                written
            }
        }

    /**
     * Writes a batch of members as one series write, inside one boundary.
     *
     * A batch write is a generic write of several rows: it edits the rows, it
     * does not move them between series and it does not change the rule of a
     * series. The rows are read inside the boundary that writes them, so the
     * comparison is against the rows as the store holds them now — the same
     * refusal the production repository makes.
     */
    suspend fun updateAll(tasks: List<Task>): List<Task> =
        writeBoundary.write {
            val uid = currentUserId()
            tasks.forEach { item ->
                val stored =
                    store[item.id.value]?.takeIf { it.userId == uid }
                        ?: throw IllegalArgumentException("Task not found or not owned: ${item.id.value}")
                TaskSeriesDecisions.requireMembershipUnchanged(stored, item)
                TaskSeriesDecisions.requireSeriesRuleUnchanged(stored, item)
            }
            writeBatch(tasks)
        }

    /**
     * Archives the whole series inside one write boundary, as production archives it
     * inside one transaction: the members are read *inside* the boundary, so a member
     * another writer adds is archived with the rest, and a refused member fails the
     * whole archive rather than leaving half of it written.
     */
    suspend fun archiveSeries(seriesId: TaskSeriesId): List<TaskId> =
        writeBoundary.write {
            val uid = currentUserId()
            val members = members(seriesId)
            if (members.isEmpty()) {
                throw IllegalStateException("Series $seriesId has no members")
            }
            // One timestamp for the whole batch, as `TaskRepository.archiveSeries`
            // reads it once: the members went away together, and an undo restores
            // them as one action.
            val now = clock.now()
            members.map { member ->
                store[member.id.value]?.takeIf { it.userId == uid }
                    ?: throw IllegalArgumentException("Task not found or not owned: ${member.id.value}")
                // Both stamps, as `softDeleteForUser` writes both:
                // `UPDATE tasks SET archived_at = :ts, updated_at = :ts`.
                store.upsert(member.copy(userId = uid, archivedAt = now, updatedAt = now))
                member.id
            }
        }

    /**
     * The task-and-series read-modify-write: the row and the members of its series
     * are read and written in one critical section, so the membership is decided
     * on the row as the store holds it *now*.
     *
     * The caller's own work — the recurrence re-plan — happens in that section
     * too, the way the production repository runs it in the same transaction.
     */
    suspend fun updateTaskOrSeries(
        taskId: TaskId,
        then: suspend (List<Task>) -> Unit,
        decide: (task: Task, members: List<Task>) -> List<Task>,
    ): List<Task> =
        writeBoundary.write {
            val uid = currentUserId()
            val task =
                store[taskId.value]?.takeIf { it.userId == uid }
                    ?: throw AppError.NotFound("Task $taskId not found", code = "task.not_found")
            val seriesMembers = task.seriesId?.let { members(it) }.orEmpty()
            val rows = decide(task, seriesMembers)
            // The same bound production puts on the decision: the answer has to
            // include the addressed task and to stay inside its series. A fake
            // that accepts what production refuses cannot fail the test that
            // production would fail.
            require(rows.any { it.id == task.id }) {
                "The decision does not include the task it is about: ${task.id}"
            }
            val ids = rows.map { it.id }
            require(ids.distinct().size == ids.size) {
                "The decision writes a row twice: $ids"
            }
            val reachable = seriesMembers.mapTo(mutableSetOf()) { it.id }.apply { add(task.id) }
            require(rows.all { it.id in reachable }) {
                "The decision reaches rows outside the series of ${task.id}: ${rows.map { it.id }}"
            }
            // The membership of the addressed row is the repository's to decide:
            // a decision that changes it is refused, the way production refuses
            // it. A fake that accepts what production refuses cannot fail the
            // test that production would fail.
            val addressed = rows.first { it.id == task.id }
            require(addressed.seriesId == task.seriesId) {
                "The decision changes the series of ${task.id}: " +
                    "${task.seriesId} -> ${addressed.seriesId}"
            }
            // The canonical source is chosen from the *whole* series as it stands
            // after this write, not from the decision's subset — an occurrence-only
            // edit answers with one row, and taking that row as the source would
            // realign the rest of the series to an occurrence whose shared fields
            // lost the race. Production computes the same thing and passes it.
            //
            // The rule itself lives in [TaskSeriesShape.workSourceOf], the same
            // function the production writer calls: a fake that decided the
            // source on its own would answer differently from the real thing.
            val postWriteSeries = seriesMembers.map { member -> rows.find { it.id == member.id } ?: member }
            val workSource = TaskSeriesShape.workSourceOf(before = seriesMembers, after = postWriteSeries)
            val written =
                if (rows.isEmpty()) {
                    emptyList()
                } else {
                    writeBatch(rows, workSource = workSource)
                }
            // The callback runs inside the write, the way production runs it in
            // the same transaction: a write it makes is a savepoint of this one.
            insideTheWrite { then(written) }
            written
        }
}
