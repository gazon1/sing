package com.singularity.todo.test.fakes

import com.singularity.todo.core.database.TaskDao
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.logic.Blocking
import com.singularity.todo.feature.tasks.domain.logic.TaskCrossRefDecisions
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesDecisions
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesShape
import com.singularity.todo.feature.tasks.domain.model.DependencyVerb
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskDocument
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.datetime.LocalDate
import kotlin.time.Clock

/**
 * The row-level writes the fake task repository makes.
 *
 * Every write here happens inside the write boundary, the way the production
 * repository runs its writes inside one transaction: the read and the write of
 * one operation are one critical section, and a failed write leaves nothing
 * behind.
 *
 * It lives in its own class because [FakeTaskRepository] has grown past the size
 * a class may hold, and because a write is a thing of its own: what the fake
 * writes, what it refuses, and what it stamps the row with.
 */
internal class FakeTaskWrites(
    private val store: InMemoryStore<Task>,
    private val dao: TaskDao,
    private val writeBoundary: FakeWriteBoundary,
    private val seriesWrites: FakeTaskSeriesWrites,
    private val currentUserId: suspend () -> UserId,
    private val clock: Clock,
) {
    /**
     * Runs after a row was created.
     *
     * A test arms it to see the row the write produced.
     *
     * It runs **after** the write committed, not inside it: it stands for the
     * screen that went away after the row was written — the row is there, and
     * the answer never came back. A hook that ran inside the write would be
     * rolled back with it, and the take-back that follows a lost write would
     * have nothing to take back.
     */
    var afterCreate: (suspend (Task) -> Unit)? = null

    /**
     * Runs before a whole-row [update] takes effect.
     *
     * A test that wants to land another write between this writer's read and its
     * write arms the hook: the hook runs inside the write boundary, so the write
     * it makes is a savepoint of the same transaction in production-shaped terms
     * and a nested write in the fake. The hook is cleared by the caller; it is
     * not a permanent listener.
     */
    var beforeUpdate: (suspend (Task) -> Unit)? = null

    /**
     * Creates the row, stamped with the current user, the way production does.
     *
     * `TaskRepositoryImpl.create` refuses a row owned by another user
     * (`assertCanWrite`) and re-stamps an accepted one with the current user id.
     * The fake used to keep the caller's id, so a row written as
     * `UserId.anonymous` — which production accepts and stamps — became a row no
     * scoped read could find: the write reported success and the task was gone.
     *
     * This was the last write path of the fake that stored a caller-supplied row
     * without stamping it, so the ownership rule is now the same everywhere in
     * the fake: validated in, stamped, answered with the stamped row.
     */
    suspend fun create(item: Task): Task {
        val written =
            writeBoundary.write {
                TaskSeriesShape.requireRuleLivesInSeries(item)
                val uid = currentUserId()
                requireOwnedByCurrentUser(item, uid)
                val stamped = item.copy(userId = uid)
                store.upsert(stamped)
                stamped
            }
        // Outside the write, because the hook stands for what happens after the
        // write committed: the row is there, and the call never came back. A
        // hook inside the write would be a write that failed, and the row would
        // be rolled back with it.
        afterCreate?.invoke(written)
        return written
    }

    suspend fun update(item: Task): Task =
        writeBoundary.write {
            // Production reads before writing and rejects updates to entities
            // that do not exist. The fake accepted them, so a test asserting
            // that behaviour could never fail here.
            val uid = currentUserId()
            store[item.id.value]?.takeIf { it.userId == uid }
                ?: throw IllegalArgumentException("Task not found or not owned: ${item.id.value}")
            requireOwnedByCurrentUser(item, uid)
            TaskSeriesShape.requireRuleLivesInSeries(item)
            beforeUpdate?.invoke(item)
            // The membership of a row is not an edit of that row: it is a
            // change of the series, and the series operations are the ones
            // that decide on it. The same refusal the production repository
            // makes — a rule checked in the fake and not in production is a
            // rule the tests do not hold the production code to.
            //
            // The row is read again after the hook, so the comparison is
            // against the row as it stands at the moment of the write.
            val current =
                store[item.id.value]?.takeIf { it.userId == uid }
                    ?: throw IllegalArgumentException("Task not found or not owned: ${item.id.value}")
            TaskSeriesDecisions.requireMembershipUnchanged(current, item)
            // The rule of a series is a shared field too: a generic write edits
            // one row and cannot re-plan the series the row belongs to. The
            // same refusal the production repository makes.
            TaskSeriesDecisions.requireSeriesRuleUnchanged(current, item)
            // The tags and the edges are cross-references: they live in
            // tables of their own, and this write does not carry them. The
            // same refusal the production repository makes.
            TaskCrossRefDecisions.requireNoCrossRefClaim(current, item)
            // Production re-stamps the row it writes with the current user
            // (`TaskWriterRepositoryImpl.writeTask`), and an anonymous row that
            // is written becomes the current user's row there. An upsert of the
            // caller's anonymous id verbatim would orphan the row instead: the
            // write reports success and the scoped reads cannot find it.
            // The cross-references are not part of the row: the production
            // write leaves them alone, because they live in tables of their
            // own. The fake keeps them in the row, so a row that was written
            // without them would lose them here and keep them there - the two
            // would answer a different question about the work.
            val written =
                item.copy(
                    userId = uid,
                    tags = current.tags,
                    blockedBy = current.blockedBy,
                    followsUp = current.followsUp,
                )
            store.upsert(written)
            seriesWrites.realign(written)
            written
        }

    /**
     * The read-modify-write, the way the production repository does it: the task
     * is read and written in one critical section, so a second writer reads what
     * the first one wrote.
     */
    suspend fun updateWith(
        id: TaskId,
        transform: (Task) -> Task,
    ): Task =
        writeBoundary.write {
            val uid = currentUserId()
            var current =
                store[id.value]?.takeIf { it.userId == uid }
                    ?: throw AppError.NotFound("Task $id not found", code = "task.not_found")
            // The hook stands for a concurrent writer that lands between the
            // read and the transform. It runs inside the write boundary so a
            // nested fake write is allowed; re-reading after it gives the
            // transform the row as a later writer left it.
            val hook = beforeUpdate
            if (hook != null) {
                beforeUpdate = null
                hook(current)
                current =
                    store[id.value]?.takeIf { it.userId == uid }
                        ?: throw AppError.NotFound("Task $id not found", code = "task.not_found")
            }
            val updated = transform(current)
            require(updated.id == id) {
                "A task update cannot change the addressed task ID: $id -> ${updated.id}"
            }
            // The same refusal the production repository makes: a generic update
            // edits a row, it does not move it between series. A rule checked in
            // the fake and not in production is a rule the tests do not hold the
            // production code to.
            TaskSeriesDecisions.requireMembershipUnchanged(current, updated)
            // The rule of a series is a shared field too: the same refusal the
            // production repository makes.
            TaskSeriesDecisions.requireSeriesRuleUnchanged(current, updated)
            // The tags and the edges are cross-references: they live in
            // tables of their own, and this write does not carry them. The
            // transform saw the row *with* them, so a difference is a change
            // the caller decided — and the same refusal the production
            // repository makes.
            TaskCrossRefDecisions.requireCrossRefsUnchanged(current, updated)
            requireOwnedByCurrentUser(updated, uid)
            TaskSeriesShape.requireRuleLivesInSeries(updated)
            if (updated == current) return@write current
            // The same stamp `update` does, and for the same reason: production
            // normalises an anonymous row to the current user before it stores
            // it, so a row the caller handed over as anonymous stays visible to
            // the current user's scoped reads.
            // The work source is asked for before the write, over the whole
            // series: an edit of an occurrence must not make that occurrence
            // the work. It is the same question the production writer asks and
            // it is asked through the same function, so the fake cannot answer
            // a series write differently from the real thing — see ADR
            // `2026-12-05-the-row-update-asks-which-row-the-work-is`.
            val workSource =
                updated.seriesId?.let { seriesId ->
                    val before = seriesWrites.members(seriesId)
                    if (before.isEmpty()) {
                        null
                    } else {
                        TaskSeriesShape.workSourceFor(before = before, updated = updated)
                    }
                }
            val written = updated.copy(userId = uid)
            store.upsert(written)
            seriesWrites.realign(workSource ?: written)
            written
        }

    suspend fun delete(id: TaskId) {
        // Production `delete` soft-deletes (sets archivedAt) and keeps the row.
        // The fake hard-deleted it, so a test asserting "the task is in the
        // trash" or "deleting twice fails" could not pass against the fake.
        val uid = currentUserId()
        val existing =
            store[id.value]?.takeIf { it.userId == uid }
                ?: throw IllegalArgumentException("Task not found or not owned: ${id.value}")
        store.upsert(existing.copy(archivedAt = clock.now()))
    }

    /**
     * Applies a document the way the production repository applies it.
     *
     * A document says what it carries: the parts it does not speak about are
     * left alone. The fake used to store the whole task, which turned an
     * absent claim into a deletion — the very defect the document type was
     * introduced to remove — and a test written against the fake would have
     * failed against the fake and passed against production.
     */
    suspend fun upsert(document: TaskDocument): Task {
        val stored = store[document.task.id.value]
        val task =
            document.task.copy(
                tags = document.tags ?: stored?.tags.orEmpty(),
                blockedBy = document.blockedBy ?: stored?.blockedBy.orEmpty(),
            )
        TaskSeriesShape.requireRuleLivesInSeries(task)
        store.upsert(task)
        // The series the row left behind is the other half of a remote
        // membership change: a series that keeps one member is a series the
        // database cannot explain, and the detach rule says the remaining
        // member leaves with the one that went. The same repair the
        // production repository makes.
        val left = stored?.seriesId
        if (left != null && left != task.seriesId) {
            val uid = currentUserId()
            val remaining =
                store.values().filter { it.userId == uid && it.seriesId == left && it.id != task.id }
            if (remaining.size == 1) {
                store.upsert(remaining.single().copy(seriesId = null, recurrence = null))
            }
        }
        return task
    }

    suspend fun reorderSubtasks(
        parentId: TaskId,
        orderedIds: List<TaskId>,
    ) {
        val now = clock.now()
        val uid = currentUserId()
        store.update { map ->
            val currentIds =
                map.values
                    .filter { it.parentTaskId == parentId && it.userId == uid && it.archivedAt == null }
                    .map { it.id.value }
                    .toSet()
            val requestedIds = orderedIds.map { it.value }
            require(requestedIds.size == currentIds.size && requestedIds.toSet() == currentIds) {
                "Reorder must include the full current subtask set for parent ${parentId.value}"
            }
            val next = map.toMutableMap()
            requestedIds.forEachIndexed { index, id ->
                val task = next[id] ?: return@forEachIndexed
                if (task.parentTaskId != parentId || task.userId != uid) return@forEachIndexed
                next[id] = task.copy(sortOrder = index, updatedAt = now)
            }
            next
        }
    }

    suspend fun complete(
        id: TaskId,
        force: Boolean,
    ): Boolean {
        val task = store[id.value] ?: return false
        if (!force && Blocking.isBlocked(task, store.values())) {
            // The same refusal the real repository makes in its statement.
            return false
        } else {
            store.upsert(task.copy(completedAt = clock.now()))
            return true
        }
    }

    suspend fun reopen(id: TaskId) {
        store[id.value]?.let { task ->
            store.upsert(task.copy(completedAt = null))
        }
    }

    suspend fun completeOccurrence(
        id: TaskId,
        completedAt: Long,
        updatedAt: Long,
        force: Boolean,
    ): Boolean {
        val task = store[id.value] ?: return false
        if (!force && Blocking.isBlocked(task, store.values())) {
            // The same refusal the real repository makes in its statement.
            return false
        } else {
            store.upsert(
                task.copy(
                    completedAt = kotlin.time.Instant.fromEpochMilliseconds(completedAt),
                    updatedAt = kotlin.time.Instant.fromEpochMilliseconds(updatedAt),
                ),
            )
            return true
        }
    }

    suspend fun moveDueDate(
        id: TaskId,
        nextDue: LocalDate,
        updatedAt: Long,
    ) {
        store[id.value]?.let { task ->
            store.upsert(
                task.copy(
                    dueDate = nextDue,
                    updatedAt = kotlin.time.Instant.fromEpochMilliseconds(updatedAt),
                ),
            )
        }
    }

    suspend fun restore(id: TaskId) {
        // The same refusal the real repository makes: only a task that is in
        // the trash can be put back out of it.
        val task = store[id.value] ?: throw IllegalArgumentException("Task $id not found")
        require(task.archivedAt != null) { "Task $id is not archived" }
        store.upsert(task.copy(archivedAt = null))
    }

    suspend fun softDelete(id: TaskId) {
        store[id.value]?.let { task ->
            val deleted = task.copy(archivedAt = clock.now())
            store.upsert(deleted)
        }
    }

    /**
     * The task carries its blocking edges, the way production resolves them
     * on read. A fake that kept the edges only in the join table would
     * answer "is this task blocked?" differently from the real thing.
     */
    suspend fun setDependencies(
        taskId: TaskId,
        deps: Set<TaskId>,
    ) {
        val uid = currentUserId().value
        dao.clearDependenciesForUser(taskId.value, uid)
        deps.forEach { dep ->
            dao.upsertDependencyForUser(taskId.value, dep.value, DependencyVerb.BLOCKS.name, uid)
        }
        store.upsert(store[taskId.value]?.copy(blockedBy = deps) ?: return)
    }

    suspend fun setDependency(
        from: TaskId,
        to: TaskId,
        verb: DependencyVerb,
        enabled: Boolean,
    ) {
        val uid = currentUserId().value
        if (enabled) {
            dao.upsertDependencyForUser(from.value, to.value, verb.name, uid)
        } else {
            dao.removeDependencyForVerb(from.value, to.value, verb.name, uid)
        }
        // Only the blocking edges travel on the task, and only while they are
        // there: the same narrowing production applies when it reads a task.
        val task = store[from.value] ?: return
        val blockedBy =
            if (verb == DependencyVerb.BLOCKS) {
                if (enabled) task.blockedBy + to else task.blockedBy - to
            } else {
                task.blockedBy
            }
        store.upsert(task.copy(blockedBy = blockedBy))
    }

    suspend fun setDependencyRelations(
        taskId: TaskId,
        relations: Map<TaskId, DependencyVerb>,
    ) {
        val uid = currentUserId().value
        dao.clearDependenciesForUser(taskId.value, uid)
        relations.forEach { (dep, verb) ->
            dao.upsertDependencyForUser(taskId.value, dep.value, verb.name, uid)
        }
        val blockedBy = relations.filterValues { it == DependencyVerb.BLOCKS }.keys
        val task = store[taskId.value] ?: return
        store.upsert(task.copy(blockedBy = blockedBy))
    }
}
