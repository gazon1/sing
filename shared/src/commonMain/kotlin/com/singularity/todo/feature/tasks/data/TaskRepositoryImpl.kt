package com.singularity.todo.feature.tasks.data

import co.touchlab.kermit.Logger
import com.singularity.todo.core.database.SyncColumns
import com.singularity.todo.core.database.TaskDao
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.database.toEpochMillis
import com.singularity.todo.core.database.toEpochMillisOrNull
import com.singularity.todo.core.database.toIsoOrNull
import com.singularity.todo.core.database.toLocalTimeIsoOrNull
import com.singularity.todo.core.database.toTask
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.platform.TimeConstants
import com.singularity.todo.core.repository.assertCanWrite
import com.singularity.todo.core.repository.assertScopeAlive
import com.singularity.todo.core.repository.observeForCurrentUser
import com.singularity.todo.core.search.FreeTextRule
import com.singularity.todo.core.search.TextMatchPlan
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.sync.SyncRepository
import com.singularity.todo.core.sync.SyncableEntity
import com.singularity.todo.core.text.TaskDescriptionHtml
import com.singularity.todo.feature.agenda.domain.logic.toDateRange
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.syncScopeForScopedUserId
import com.singularity.todo.feature.search.domain.port.SearchTextIndex
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.domain.model.TagEditActor
import com.singularity.todo.feature.tasks.blockingDependencyIdsForUser
import com.singularity.todo.feature.tasks.domain.TaskDomain
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesDecisions
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesShape
import com.singularity.todo.feature.tasks.domain.model.DependencyVerb
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskDocument
import com.singularity.todo.feature.tasks.domain.model.TaskFilter
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.port.DependencyValidator
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.feature.tasks.followUpDependencyIdsForUser
import com.singularity.todo.feature.tasks.freshTask
import com.singularity.todo.feature.tasks.withExtras
import com.singularity.todo.feature.tasks.withScopedExtras
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.datetime.LocalDate
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlin.time.Clock

@OptIn(ExperimentalCoroutinesApi::class)
class TaskRepositoryImpl(
    private val taskDao: TaskDao,
    private val textIndex: SearchTextIndex,
    private val clock: Clock,
    private val currentUser: ProfileAwareCurrentUser,
    private val syncRepository: SyncRepository,
    private val unitOfWork: UnitOfWork,
    private val dependencyValidator: DependencyValidator,
    private val log: Logger = Logger.withTag("TaskRepository"),
) : TaskRepository {
    private val writer: TaskWriter =
        TaskWriter(
            taskDao = taskDao,
            currentUser = currentUser,
            syncRepository = syncRepository,
            unitOfWork = unitOfWork,
            clock = clock,
        )

    private val documentWriter: TaskDocumentWriter =
        TaskDocumentWriter(
            taskDao = taskDao,
            currentUser = currentUser,
            dependencyValidator = dependencyValidator,
            log = log,
        )

    // ── Helpers ────────────────────────────────────────────────────────────────

    // ── GenericUserScopedRepository ───────────────────────────────────────────

    override suspend fun currentUserId(): com.singularity.todo.core.ids.UserId = currentUser.scopedUserId.value

    override fun observeAll(): Flow<List<Task>> =
        currentUser.observeForCurrentUser { uid ->
            taskDao.withExtras(uid, taskDao.watchActive(uid.value))
        }

    override fun observeArchivableCount(): Flow<Int> =
        currentUser.observeForCurrentUser { uid ->
            taskDao.watchArchivableCountForUser(uid.value)
        }

    override fun observe(id: TaskId): Flow<Task?> =
        currentUser.observeForCurrentUser { uid ->
            combine(
                taskDao.watchByIdForUser(id.value, uid.value),
                taskDao.blockingDependencyIdsForUser(id.value, uid.value),
                taskDao.followUpDependencyIdsForUser(id.value, uid.value),
                taskDao.getTagIdsForUser(id.value, uid.value),
            ) { entity, depIds, followUpIds, tagIds ->
                if (entity?.userId == uid.value) {
                    entity.toTask(
                        blockedBy = depIds.map { TaskId.fromString(it) }.toSet(),
                        followsUp = followUpIds.map { TaskId.fromString(it) }.toSet(),
                        tags = tagIds.map { TagId.fromString(it) },
                    )
                } else {
                    null
                }
            }
        }

    override fun observeByFilter(filter: TaskFilter): Flow<List<Task>> {
        // A filter that looks for a word asks the index, like the search does —
        // through the one port, so that the two answers cannot drift apart. The
        // index is scoped to the current user itself, so this path does not go
        // through the scoping below.
        //
        // The filter states the mode it searches in (F6, F8). In the word mode
        // the index answers; in the contains mode the index cannot answer at
        // all — it stores words, not character positions — so the rows are read
        // and matched in memory, the same answer the search screen gives.
        if (filter is TaskFilter.Search) {
            // The index answers with the record and the place the word was
            // found; a filter asks for the record, and the position is the
            // search screen's business.
            val rule = FreeTextRule.singleTerm(filter.query)
            return when (rule.plan(filter.mode)) {
                is TextMatchPlan.Narrowed -> {
                    textIndex
                        .observeTasks(rule.indexQuery(filter.mode))
                        .map { rows -> rows.map { it.record } }
                }

                TextMatchPlan.BroadScan -> {
                    observeAll().map { tasks ->
                        tasks.filter { task -> TaskDomain.matches(filter.mode, task, filter.query) }
                    }
                }
            }
        }
        return currentUser.observeForCurrentUser { uid ->
            val today =
                LocalDate
                    .fromEpochDays(
                        clock.now().toEpochMilliseconds() / TimeConstants.MILLIS_PER_DAY,
                    ).toString()

            val entityFlow: Flow<List<TaskEntity>> =
                when (filter) {
                    is TaskFilter.Today -> {
                        taskDao.watchByDate(uid.value, today)
                    }

                    is TaskFilter.Upcoming -> {
                        taskDao.watchUpcoming(uid.value, today, today)
                    }

                    is TaskFilter.Someday -> {
                        taskDao.watchSomeday(uid.value)
                    }

                    is TaskFilter.NotDeferred -> {
                        // The name is the rule: not in the trash, not deferred. The
                        // query says the same, so a reader does not have to be told
                        // not to trust the name. `All` is the wider question and keeps
                        // `watchActive`; if this read went back to `watchActive` the
                        // two filters would answer one question under two names.
                        taskDao.watchNotDeferred(uid.value)
                    }

                    is TaskFilter.Trash -> {
                        taskDao.watchTrash(uid.value)
                    }

                    is TaskFilter.All -> {
                        taskDao.watchActive(uid.value)
                    }

                    is TaskFilter.ByProject -> {
                        taskDao.watchByProject(uid.value, filter.id.value)
                    }

                    is TaskFilter.Pinned -> {
                        taskDao.watchPinned(uid.value)
                    }

                    is TaskFilter.ByTag -> {
                        taskDao.watchByTag(uid.value, filter.id.value)
                    }

                    is TaskFilter.ByDateRange -> {
                        taskDao.watchByDateRange(
                            uid.value,
                            filter.from.toString(),
                            filter.to.toString(),
                        )
                    }

                    is TaskFilter.ByStatuses -> {
                        flowOf(emptyList())
                    }

                    is TaskFilter.ByTags -> {
                        val tagIds = filter.ids.map { it.value }
                        if (filter.matchAll) {
                            taskDao.watchByAllTags(uid.value, tagIds, tagIds.size)
                        } else {
                            taskDao.watchByAnyTag(uid.value, tagIds)
                        }
                    }

                    is TaskFilter.ByPriorities -> {
                        taskDao.watchByPriorities(
                            uid.value,
                            filter.priorities.map { it.name },
                        )
                    }

                    is TaskFilter.ByRegexp -> {
                        taskDao.watchByRegexp(uid.value, filter.pattern)
                    }

                    is TaskFilter.ByDateBucket -> {
                        val range = filter.bucket.toDateRange(filter.today)
                        taskDao.watchByDateRange(uid.value, range.from.toString(), range.to.toString())
                    }
                }

            taskDao.withExtras(uid, entityFlow)
        }
    }

    override fun observeByDate(date: LocalDate): Flow<List<Task>> =
        currentUser.observeForCurrentUser { uid ->
            taskDao.withExtras(uid, taskDao.watchByDate(uid.value, date.toString()))
        }

    override fun observeSubtasks(parentId: TaskId): Flow<List<Task>> =
        currentUser.observeForCurrentUser { uid ->
            // Selector-scoped: the edges of this parent's subtasks, read through the
            // same parent as the rows. The profile-wide read materialised every tag
            // edge of the profile to enrich them, and an id list would have bound one
            // parameter per subtask with nothing capping how many a parent may have.
            withScopedExtras(
                source = taskDao.watchSubtasksForUser(parentId.value, uid.value),
                tagsFlow = taskDao.observeTagCrossRefsOfSubtasks(parentId.value, uid.value),
                dependenciesFlow = taskDao.observeDependencyCrossRefsOfSubtasks(parentId.value, uid.value),
            )
        }

    override suspend fun reorderSubtasks(
        parentId: TaskId,
        orderedIds: List<TaskId>,
    ): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val now = clock.now().toEpochMilliseconds()
                val uid = currentUser.scopedUserId.value
                taskDao.reorderSubtasksForUser(
                    parentId = parentId.value,
                    orderedIds = orderedIds.map { it.value },
                    updatedAt = now,
                    userId = uid.value,
                )
                orderedIds.forEach { id -> writer.enqueueFresh(id) }
            }
        }

    /**
     * New subtasks append after the parent's current children.
     *
     * The order is the number the user gave the row, so a freshly created
     * subtask that kept the default `0` would jump to the top of a list that
     * has already been ordered. We only assign when the caller left the
     * default: an explicit value (restore/import paths) is kept as-is.
     */
    private suspend fun Task.withAssignedSubtaskSortOrder(uid: com.singularity.todo.core.ids.UserId): Task {
        val parentId = parentTaskId ?: return this
        if (sortOrder != 0) return this
        val maxSortOrder =
            taskDao.maxSubtaskSortOrderForUser(parentId.value, uid.value) ?: return this
        return copy(sortOrder = maxSortOrder + 1)
    }

    override suspend fun create(item: Task): Result<Task> =
        runCatchingCancellable {
            unitOfWork.write {
                val currentUid = currentUser.scopedUserId.value
                currentUser.assertCanWrite(entityId = item.syncId, entityUserId = item.userId)
                // A rule implies a series (FR-001). Every writer passes here — the two
                // UI doors, an AI tool, the MCP server — so the refusal lives here
                // rather than in the doors.
                TaskSeriesShape.requireRuleLivesInSeries(item)
                val toInsert = item.copy(userId = currentUid).withAssignedSubtaskSortOrder(currentUid)
                taskDao.upsert(toInsert.toEntity())
                writer.saveOutgoingLinks(
                    toInsert.id,
                    toInsert.description,
                    toInsert.descriptionHtml,
                    toInsert.updatedAt.toEpochMilliseconds(),
                )
                toInsert.tags.forEach { tagId ->
                    taskDao.upsertTagCrossRefForUser(toInsert.id.value, tagId.value, currentUid.value)
                }
                // The follow-up edges land in the same unit of work as the row.
                // A task created as a child of another carries the relation from
                // its first version, and a create that reports success has the
                // link the caller asked for — a second write could fail after
                // the row was already there.
                toInsert.followsUp.forEach { depId ->
                    taskDao.upsertDependencyForUser(
                        toInsert.id.value,
                        depId.value,
                        DependencyVerb.FOLLOWS_UP.name,
                        currentUid.value,
                    )
                }
                // The push carries what the database holds. The create wrote the tags
                // a moment ago, and the edges it did not write are the ones the
                // database does not have — an edge the caller carried but the create
                // did not write would be a claim about an edge that is not there.
                writer.enqueueFresh(toInsert.id)
                toInsert.normalizedDescription()
            }
        }

    override suspend fun update(item: Task): Result<Task> =
        runCatchingCancellable {
            unitOfWork.write {
                val written = writer.writeWholeRow(item)
                // The patch is enqueued here, in the transaction that wrote the row:
                // the row and the patch that describes it commit together.
                writer.enqueueFresh(written.id)
                written
            }
        }

    override suspend fun updateWith(
        id: TaskId,
        transform: (Task) -> Task,
    ): Result<Task> = writer.updateWith(id, transform)

    /**
     * Writes [item] as a whole row — the row, its links, the series repair around it
     * and the patch that describes it, as one unit of work.
     *
     * The caller of this function is inside a transaction; a caller that had to
     * read the row first reads it through [updateWith], which reads it inside the
     * same transaction.
     *
     * The patch that describes the row is enqueued by the caller, in that same
     * transaction — the row and the patch that describes it commit together.
     */

    override suspend fun createSeries(tasks: List<Task>): Result<List<Task>> =
        runCatchingCancellable {
            unitOfWork.write {
                val currentUid = currentUser.scopedUserId.value
                // A batch is either one series — every member carries the same id —
                // or a batch of tasks that stand alone. A batch that claims to be
                // one series and carries two ids is two stories in one write, and
                // the write path cannot know which of the two was meant.
                require(TaskSeriesShape.isOneSeriesOrStandalone(tasks)) {
                    "A series is written with one series id, not several: ${tasks.map { it.seriesId }}"
                }
                // The alignment belongs to a series: a batch of tasks that stand
                // alone keeps what each row says about itself.
                val aligned = TaskSeriesShape.alignedIfOneSeries(tasks)
                aligned.forEach(TaskSeriesShape::requireRuleLivesInSeries)
                aligned.map { item ->
                    currentUser.assertCanWrite(entityId = item.syncId, entityUserId = item.userId)
                    val toInsert = item.copy(userId = currentUid)
                    taskDao.upsert(toInsert.toEntity())
                    writer.saveOutgoingLinks(
                        toInsert.id,
                        toInsert.description,
                        toInsert.descriptionHtml,
                        toInsert.updatedAt.toEpochMilliseconds(),
                    )
                    toInsert.tags.forEach { tagId ->
                        taskDao.upsertTagCrossRefForUser(toInsert.id.value, tagId.value, currentUid.value)
                    }
                    // Same transaction as the row, same reason as `create`: a
                    // member that was asked to carry a follow-up edge carries it.
                    toInsert.followsUp.forEach { depId ->
                        taskDao.upsertDependencyForUser(
                            toInsert.id.value,
                            depId.value,
                            DependencyVerb.FOLLOWS_UP.name,
                            currentUid.value,
                        )
                    }
                    // The push carries what the database holds — the row, the tags
                    // just written, and the edges the create did not write and the
                    // database therefore does not have.
                    writer.enqueueFresh(toInsert.id)
                    toInsert.normalizedDescription()
                }
            }
        }

    override suspend fun updateAll(tasks: List<Task>): Result<List<Task>> =
        runCatchingCancellable {
            unitOfWork.write {
                // A batch write is a generic write of several rows: it edits the
                // rows, it does not move them between series and it does not
                // change the rule of a series. The rows are read inside the
                // transaction that writes them, so the comparison is against
                // the rows as the database holds them now.
                val uid = currentUser.scopedUserId.value.value
                tasks.forEach { item ->
                    val stored =
                        taskDao.getByIdForUser(item.id.value, uid)?.toTask()
                            ?: throw IllegalArgumentException("Task not found: ${item.id.value}")
                    TaskSeriesDecisions.requireMembershipUnchanged(stored, item)
                    TaskSeriesDecisions.requireSeriesRuleUnchanged(stored, item)
                }
                val written = writer.writeSeriesBatch(tasks)
                // The patches are enqueued in the transaction that wrote the rows:
                // the rows and the patches that describe them commit together.
                written.forEach { writer.enqueueFresh(it.id) }
                written
            }
        }

    override suspend fun updateTaskOrSeries(
        taskId: TaskId,
        then: suspend (List<Task>) -> Unit,
        decide: (task: Task, members: List<Task>) -> List<Task>,
    ): Result<List<Task>> = writer.updateTaskOrSeries(taskId, then, decide)

    override suspend fun startRecurringSeries(
        taskId: TaskId,
        seriesId: TaskSeriesId,
        rule: RecurrenceSpec,
    ): Result<Task> =
        runCatchingCancellable {
            writer.startRecurringSeries(taskId, seriesId, rule)
        }

    override suspend fun adoptIntoSeries(
        taskId: TaskId,
        seriesId: TaskSeriesId,
        then: suspend (Task) -> Unit,
    ): Result<Task> = writer.adoptIntoSeries(taskId, seriesId, then)

    override suspend fun detachFromSeries(
        taskId: TaskId,
        decide: (task: Task, members: List<Task>) -> List<Task>,
    ): Result<Task> = writer.detachFromSeries(taskId, decide)

    /**
     * The planned detach: the rows that leave the series as the materialisation
     * decides it — the row that falls out of the window and the row the
     * ceiling rotates out.
     *
     * The rows are read inside the transaction that writes them, and the write
     * is derived from the row the database holds: the caller names the rows,
     * the repository decides what they become. A row that is not in the
     * series is refused, and the refusal leaves the series as it was.
     */
    override suspend fun detachRowsFromSeries(
        seriesId: TaskSeriesId,
        rowIds: List<TaskId>,
    ): Result<List<Task>> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value
                val rows =
                    rowIds.map { id ->
                        taskDao.freshTask(id.value, uid)
                            ?: throw AppError.NotFound("Task $id not found", code = "task.not_found")
                    }
                rows.map { row ->
                    // The timestamp moves with the work: the row is written as the
                    // database holds it, with the membership and the rule gone.
                    // The stamp the writer puts on it is the writer's business —
                    // the detach itself changes where the row belongs, not what
                    // it is.
                    val detached = row.copy(seriesId = null, recurrence = null)
                    // The rule is the one the user-driven detach holds to: the
                    // row leaves the series and keeps the work.
                    TaskSeriesDecisions.requirePlannedDetach(seriesId, row, detached)
                    val written = writer.writeTask(detached)
                    // The patch is enqueued here, in the transaction that wrote
                    // the row: the row and the patch that describes it commit
                    // together.
                    writer.enqueueFresh(written.id)
                    written
                }
            }
        }

    override suspend fun archiveSeries(seriesId: TaskSeriesId): Result<List<TaskId>> = writer.archiveSeries(seriesId)

    override suspend fun mergeSeries(
        seriesId: TaskSeriesId,
        otherSeriesId: TaskSeriesId,
        decide: (members: List<Task>, others: List<Task>) -> List<Task>,
    ): Result<List<Task>> = writer.mergeSeries(seriesId, otherSeriesId, decide)

    override fun observeSeries(seriesId: TaskSeriesId): Flow<List<Task>> =
        currentUser.observeForCurrentUser { uid ->
            // The same selector-scoped shape: the series answers for its own rows and
            // its own edges, not for the profile's.
            withScopedExtras(
                source = taskDao.observeSeriesForUser(seriesId.value, uid.value),
                tagsFlow = taskDao.observeTagCrossRefsOfSeries(seriesId.value, uid.value),
                dependenciesFlow = taskDao.observeDependencyCrossRefsOfSeries(seriesId.value, uid.value),
            )
        }

    override suspend fun seriesMembers(seriesId: TaskSeriesId): List<Task> = writer.seriesMembers(seriesId)

    override suspend fun legacyRecurringTasks(): List<Task> {
        val uid = currentUser.scopedUserId.value.value
        val rows = taskDao.legacyRecurringForUser(uid)
        if (rows.isEmpty()) return emptyList()
        // The tags live in a cross-ref table, so the rows are completed with them:
        // the occurrences the repair builds inherit the work, tags included.
        val tagRefs =
            taskDao
                .listAllTagsForUser(uid)
                .groupBy { it.taskId }
                .mapValues { (_, refs) -> refs.map { TagId.fromString(it.tagId) } }
        return rows.map { row -> row.toTask(tags = tagRefs[row.id].orEmpty()) }
    }

    override suspend fun delete(id: TaskId): Result<Unit> = softDelete(id)

    /**
     * Hard-deletes every task of the active profile, archived ones included.
     *
     * ## Why the delete travels to the server as an archive
     *
     * The rows are gone locally — that is the point of the wipe — but the server
     * still holds them, and this codebase has no tombstone: a delete travels as
     * state (`archivedAt`), which is what `softDelete` pushes. So every removed
     * task is enqueued as archived, and the server's copy says what the local
     * wipe means. Enqueueing nothing would leave the server calling them live,
     * and the next pull would bring them back.
     *
     * The snapshot is taken *before* the delete: afterwards the rows are gone and
     * there is nothing left to describe.
     */
    override suspend fun deleteAllForUser(userId: UserId): Result<Int> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = userId.value
                val doomed = taskDao.listAllForUser(uid)
                // The tag and dependency lists are read while they still exist: the
                // pushed copy of a wiped task is a faithful one, not a task that
                // never had tags.
                val tagRefs =
                    taskDao
                        .listAllTagsForUser(uid)
                        .groupBy { it.taskId }
                        .mapValues { (_, rows) -> rows.map { TagId.fromString(it.tagId) } }
                val depRefs =
                    taskDao
                        .listAllDependenciesForUser(uid)
                        .filter { it.verb == DependencyVerb.BLOCKS.name }
                        .groupBy { it.taskId }
                        .mapValues { (_, rows) -> rows.map { TaskId.fromString(it.dependsOnTaskId) }.toSet() }
                val now = clock.now()
                // The cross-references first: they carry no owner column of their
                // own, so the tasks they point at can be deleted without taking them
                // along.
                taskDao.deleteTagRefsForUser(uid)
                taskDao.deleteDependenciesForUser(uid)
                taskDao.deleteChecklistItemsForUser(uid)
                val removed = taskDao.deleteAllForUser(uid)
                // One batch, one pass: the per-entity path wrote the sync clock to
                // disk for every task it removed, and a wipe of ten thousand rows paid
                // that ten thousand times.
                val tombstones: List<SyncableEntity> =
                    doomed.map { row ->
                        val task =
                            row.toTask(
                                tags = tagRefs[row.id].orEmpty(),
                                blockedBy = depRefs[row.id].orEmpty(),
                            )
                        task.copy(archivedAt = task.archivedAt ?: now)
                    }
                syncRepository.enqueue(tombstones, syncScopeForScopedUserId(userId)).getOrThrow()
                removed
            }
        }

    override suspend fun deleteAllForCurrentProfile(): Result<Int> = deleteAllForUser(currentUser.scopedUserId.value)

    // ── Remote apply (pull handler) ────────────────────────────────────────────

    override suspend fun upsert(document: TaskDocument): Task {
        val task = document.task
        // One unit of work: the document that arrives either lands whole or does
        // not land at all. A pull that wrote the row and then lost the tags
        // would leave the series saying two things about the work — the very
        // divergence this path exists to repair.
        unitOfWork.write {
            currentUser.assertScopeAlive(task.userId)
            // A pulled document is a write like any other: a rule that arrived
            // without a series id is the forbidden shape (FR-001), and adopting it
            // would leave the launch repair to clean up after the network.
            TaskSeriesShape.requireRuleLivesInSeries(task)
            if (task.userId == currentUser.scopedUserId.value) {
                // The row as the database held it before the arrival: a remote
                // membership change is told by the difference between the row
                // that was there and the row that arrived.
                val previous = taskDao.getByIdForUser(task.id.value, task.userId.value)?.toTask()
                // The row that arrived.
                taskDao.upsert(task.toEntity())
                // The parts of the document that are not the row — and only the
                // parts the document speaks about.
                documentWriter.writeParts(task, document)
                // A row that arrives from another device is the newest word about the work:
                // the device that wrote it had already made the whole series say the same
                // thing. So the local series follows it, and the rows that changed are pushed
                // back — otherwise the two devices keep saying different things about one
                // piece of work, and the series is a name for nothing.
                //
                // The tags are the exception when the document says nothing about them:
                // the arrival of a row with no claim about the tags says nothing about
                // the tags of the other members either, so the repair leaves them be.
                writer.realignSeries(task, tagsClaimed = document.tags != null)
                // The series the row left behind is the other half of the
                // change: a series that keeps one member is a series the
                // database cannot explain, and the detach rule says the
                // remaining member leaves with the one that went.
                repairSeriesLeftBehind(previous, task)
            } else {
                // A row of another account — the lost-race path writes the row's own
                // shadow — is that account's business: this device stores it and does
                // not rewrite rows it does not own. The links it already carried are
                // kept, because this device cannot write them for a row of another
                // profile and an `@Upsert` would reset them to nothing. A row that
                // is new here has no links to keep: this device does not derive them
                // either, because deriving them would be a write to another
                // account's row.
                val previous = taskDao.getByIdForUser(task.id.value, task.userId.value)
                taskDao.upsert(task.toEntity(outgoingLinks = previous?.outgoingLinks ?: EMPTY_LINKS))
            }
        }
        return task
    }

    /**
     * Reconciles the series a remote row left behind.
     *
     * A remote document may change the membership of a row — that is what the
     * other device decided, and the local write path is not what decides it.
     * But the series the row left is the other half of that change, and the
     * local database has to end up in a state it can explain: a series that
     * keeps one member is a series the database cannot explain, and the detach
     * rule says the remaining member leaves with the one that went.
     *
     * A series that keeps two or more members is still a series: there is
     * nothing to reconcile. The member that is left is written and the patch
     * that describes it is pushed, in the same transaction that applied the
     * document.
     *
     * @param previous the row as the database held it before the arrival.
     * @param incoming the row that arrived.
     */
    private suspend fun repairSeriesLeftBehind(
        previous: Task?,
        incoming: Task,
    ) {
        val left = previous?.seriesId ?: return
        if (left == incoming.seriesId) return
        val uid = currentUser.scopedUserId.value.value
        val remaining = taskDao.getSeriesForUser(left.value, uid).filter { it.id != incoming.id.value }
        // A series of two or more is still a series: nothing to reconcile.
        if (remaining.size != 1) return
        val member = remaining.single().toTask()
        // The member leaves the way a planned detach leaves a row: it keeps the
        // work and loses the series id and the rule that went with it.
        val detached = member.copy(seriesId = null, recurrence = null)
        writer.writeTask(detached)
        writer.enqueueFresh(member.id)
    }

    override suspend fun softDelete(id: TaskId): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value
                currentUser.assertScopeAlive(uid)
                val ts = clock.now().toEpochMilliseconds()
                val rows = taskDao.softDeleteForUser(id.value, ts, uid.value)
                require(rows > 0) { "Task $id not found or not owned by current user" }
                writer.enqueueFresh(id)
            }
        }

    /**
     * Deletes the task of [id] in the namespace of [owner].
     *
     * The owner is named rather than read: the ordinary delete resolves the
     * namespace from the ambient identity at the moment of the call, and the profile
     * can change between the moment the caller decided which namespace it was
     * talking about and the moment the row is found. Here the row is found by
     * [owner] itself, so the delete either takes the row of the namespace it names
     * or changes nothing.
     *
     * ## Nothing is queued here
     *
     * This is the apply of a delete that **arrived**: the server's own event, and
     * not the user's action. The server already holds the delete, so a patch queued
     * here would travel back as an echo of it under a new identity, and the account
     * would see a change that nobody asked for. So the namespace-bound delete
     * changes the local state of the namespace and stops there.
     *
     * The user's own delete is a different operation: it announces itself to the
     * server, and it queues its patch exactly as it always did.
     */
    override suspend fun deleteInNamespace(
        id: TaskId,
        owner: UserId,
    ): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                currentUser.assertScopeAlive(owner)
                val ts = clock.now().toEpochMilliseconds()
                val rows = taskDao.softDeleteForUser(id.value, ts, owner.value)
                require(rows > 0) { "Task $id not found or not owned by $owner" }
            }
        }

    override suspend fun restore(id: TaskId): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val ts = clock.now().toEpochMilliseconds()
                val rows = taskDao.restoreForUser(id.value, ts, currentUser.scopedUserId.value.value)
                require(rows > 0) { "Task $id not found, not owned by current user, or not archived" }
                writer.enqueueFresh(id)
            }
        }

    override suspend fun complete(
        id: TaskId,
        force: Boolean,
    ): Result<Boolean> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value.value
                val ts = clock.now().toEpochMilliseconds()
                val rows =
                    if (force) {
                        taskDao.markCompleteForUser(id.value, ts, uid)
                    } else {
                        taskDao.markCompleteIfNotBlockedForUser(id.value, ts, uid, DependencyVerb.BLOCKS.name)
                    }
                if (rows > 0) {
                    writer.enqueueFresh(id)
                    true
                } else {
                    // Zero rows means either that the task is not ours (or is gone)
                    // or that the write was refused because a prerequisite is still
                    // open. The two are told apart by asking whether the task is
                    // there at all.
                    val exists = taskDao.getByIdForUser(id.value, uid) != null
                    if (exists) {
                        false
                    } else {
                        throw IllegalArgumentException("Task $id not found or not owned by current user")
                    }
                }
            }
        }

    override suspend fun reopen(id: TaskId): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value.value
                val ts = clock.now().toEpochMilliseconds()
                val rows = taskDao.markIncompleteForUser(id.value, ts, uid)
                require(rows > 0) { "Task $id not found or not owned by current user" }
                writer.enqueueFresh(id)
            }
        }

    override suspend fun completeOccurrence(
        id: TaskId,
        completedAt: Long,
        updatedAt: Long,
        force: Boolean,
    ): Result<Boolean> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value.value
                val rows =
                    if (force) {
                        taskDao.markCompleteForUser(id.value, completedAt, uid)
                    } else {
                        taskDao.markCompleteIfNotBlockedForUser(id.value, completedAt, uid, DependencyVerb.BLOCKS.name)
                    }
                if (rows > 0) {
                    writer.enqueueFresh(id)
                    true
                } else {
                    // Zero rows means either that the task is not ours (or is gone)
                    // or that the write was refused because a prerequisite is still
                    // open. The two are told apart by asking whether the task is
                    // there at all.
                    val exists = taskDao.getByIdForUser(id.value, uid) != null
                    if (exists) {
                        false
                    } else {
                        throw IllegalArgumentException("Task $id not found or not owned by current user")
                    }
                }
            }
        }

    override suspend fun moveDueDate(
        id: TaskId,
        nextDue: LocalDate,
        updatedAt: Long,
    ): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value.value
                val rows = taskDao.setDueDateForUser(id.value, nextDue.toIsoOrNull(), updatedAt, uid)
                require(rows > 0) { "Task $id not found or not owned by current user" }
                // dueDate is a serialised field of Task, so the roll-forward has to sync.
                writer.enqueueFresh(id)
            }
        }

    override suspend fun blockedTaskIds(taskIds: Collection<TaskId>): Set<TaskId> {
        if (taskIds.isEmpty()) return emptySet()
        val uid = currentUser.scopedUserId.value.value
        val ids = taskDao.blockedTaskIdsForUser(taskIds.map { it.value }, uid, DependencyVerb.BLOCKS.name)
        return ids.map { TaskId.fromString(it) }.toSet()
    }

    override suspend fun openBlockersOf(taskId: TaskId): List<Task> {
        val uid = currentUser.scopedUserId.value.value
        return taskDao
            .blockingTasksForUser(taskId.value, uid, DependencyVerb.BLOCKS.name)
            .map { it.toTask() }
    }

    override suspend fun togglePinned(id: TaskId): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val task =
                    taskDao.getByIdForUser(id.value, currentUser.scopedUserId.value.value)
                        ?: throw IllegalArgumentException("Task not found: ${id.value}")
                val ts = clock.now().toEpochMilliseconds()
                val rows = taskDao.setPinnedForUser(id.value, !task.isPinned, ts, currentUser.scopedUserId.value.value)
                require(rows > 0) { "Task $id not found or not owned by current user" }
                writer.enqueueFresh(id)
            }
        }

    override fun getTagIds(taskId: TaskId): Flow<List<TagId>> =
        currentUser.observeForCurrentUser { uid ->
            taskDao.getTagIdsForUser(taskId.value, uid.value).map { it.map { id -> TagId.fromString(id) } }
        }

    override suspend fun exists(id: TaskId): Boolean {
        val uid = currentUser.scopedUserId.value.value
        return taskDao.getByIdForUser(id.value, uid) != null
    }

    override suspend fun get(id: TaskId): Task? {
        // Scoped: the unscoped getById would return another user's task.
        val uid = currentUser.scopedUserId.value.value
        return taskDao.getByIdForUser(id.value, uid)?.toTask()
    }

    override suspend fun setTags(
        taskId: TaskId,
        tagIds: List<TagId>,
        actor: TagEditActor,
    ): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                // A replacement states the whole set: what the caller says the task
                // carries, whether or not it carried it before. The writer reads the
                // set inside this transaction, writes it and enqueues the patch that
                // describes it — the set and the patch commit together.
                writer.writeTagSet(taskId, actor) { tagIds.toSet() }
            }
        }

    override suspend fun addTags(
        taskId: TaskId,
        tagIds: Collection<TagId>,
        actor: TagEditActor,
    ): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                // The set is read inside the transaction that writes it, so the delta
                // is computed from the set the database holds at the moment of the
                // write — not from the set it held before another writer changed it.
                writer.writeTagSet(taskId, actor) { current -> current + tagIds }
            }
        }

    override suspend fun removeTags(
        taskId: TaskId,
        tagIds: Collection<TagId>,
        actor: TagEditActor,
    ): Result<Boolean> =
        runCatchingCancellable {
            unitOfWork.write {
                // Whether the set moved is what the undo needs to know: a write that
                // changes nothing is not a claim.
                writer.writeTagSet(taskId, actor) { current -> current - tagIds.toSet() }
            }
        }

    override suspend fun setDependencies(
        taskId: TaskId,
        deps: Set<TaskId>,
    ): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value.value
                require(taskDao.getByIdForUser(taskId.value, uid) != null) { "Task $taskId not found" }
                dependencyValidator.assertNoCycles(taskId, deps).getOrThrow()

                // `SetDependencies` carries the *blocking* set, and the table also holds
                // the ordering edges (FOLLOWS_UP and friends). Filtering by verb is what
                // keeps a save of the blocking set from erasing a follow-up edge the
                // picker never mentioned: the old code read every edge and removed
                // everything outside `desired`, so the two verbs could not coexist.
                val desired = deps.map { it.value }.toSet()
                val existingBlocking =
                    taskDao
                        .getBlockingEdgeIdsForUserOnce(taskId.value, uid, DependencyVerb.BLOCKS.name)
                        .toSet()

                (existingBlocking - desired).forEach { depId ->
                    taskDao.removeDependencyForVerb(taskId.value, depId, DependencyVerb.BLOCKS.name, uid)
                }

                desired.forEach { depId ->
                    taskDao.upsertDependencyForUser(taskId.value, depId, DependencyVerb.BLOCKS.name, uid)
                }

                // Same as setTags: `blockedBy` is part of the synced payload.
                writer.enqueueFresh(taskId)
            }
        }

    override suspend fun setDependency(
        from: TaskId,
        to: TaskId,
        verb: DependencyVerb,
        enabled: Boolean,
    ): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value.value
                require(taskDao.getByIdForUser(from.value, uid) != null) { "Task $from not found" }
                if (enabled) {
                    // The last word on cycles, not the picker's preview. The picker
                    // refuses a candidate it can see would close one, but between that
                    // answer and this write the graph can move — a sync, another
                    // device, a second window — so the edge is validated here, against
                    // the state it is actually about to join. The ordering graph
                    // covers every verb: a follow-up orders the work just as a block
                    // does.
                    dependencyValidator.assertNoCycles(from, setOf(to)).getOrThrow()
                    taskDao.upsertDependencyForUser(from.value, to.value, verb.name, uid)
                } else {
                    // Removing an edge cannot close a cycle, so it needs no walk.
                    taskDao.removeDependencyForVerb(from.value, to.value, verb.name, uid)
                }
                writer.enqueueFresh(from)
            }
        }

    override suspend fun setDependencyRelations(
        taskId: TaskId,
        relations: Map<TaskId, DependencyVerb>,
    ): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value.value
                require(taskDao.getByIdForUser(taskId.value, uid) != null) { "Task $taskId not found" }

                // Validate every edge the map asks for, not just the blocking ones: a
                // follow-up orders the work as surely as a block, so a cycle closed by
                // one is still a cycle.
                dependencyValidator.assertNoCycles(taskId, relations.keys).getOrThrow()

                // The edges are read once, inside the transaction that writes them:
                // a Flow is observed outside it and cannot see what the transaction
                // itself has written.
                val existingEdges = taskDao.getTypedDependenciesForUserOnce(taskId.value, uid)
                val existing = existingEdges.map { it.dependsOnTaskId }.toSet()
                val desired = relations.keys.map { it.value }.toSet()

                // Remove edges no longer desired (any verb).
                (existing - desired).forEach { depId ->
                    taskDao.removeDependencyForUser(taskId.value, depId, uid)
                }

                // Upsert desired edges with their verbs (verb change = one upsert).
                desired.forEach { depId ->
                    val verb = relations[TaskId.fromString(depId)] ?: DependencyVerb.BLOCKS
                    taskDao.upsertDependencyForUser(taskId.value, depId, verb.name, uid)
                }

                writer.enqueueFresh(taskId)
            }
        }
}

/**
 * The row of a task.
 *
 * [outgoingLinks] is passed in rather than taken from the domain: the links
 * live in the row, and the domain task has no field for them — they are
 * *derived* from the description by whoever writes the row. The default derives
 * them from this task's own description, which is right for every write that
 * writes the row of the task it is given. A writer that writes the row of
 * *another* task — the repair of a series, the row of a profile this device is
 * not on — passes the links that belong to that row instead.
 *
 * A mapper that left the column out would let `@Upsert` reset it to "[]", and
 * the links of a task would vanish with every write that did not mention them.
 */
internal fun Task.toEntity(outgoingLinks: String = linksJsonOf(description, descriptionHtml)): TaskEntity =
    TaskEntity(
        id = id.value,
        title = title,
        description = TaskDescriptionHtml.storedPlain(descriptionHtml, description),
        descriptionHtml = TaskDescriptionHtml.storedHtml(descriptionHtml, description),
        priority = priority,
        kind = kind,
        projectId = projectId?.value,
        parentTaskId = parentTaskId?.value,
        sortOrder = sortOrder,
        dueDate = dueDate?.toIsoOrNull(),
        dueTime = dueTime.toLocalTimeIsoOrNull(),
        startDate = startDate?.toIsoOrNull(),
        startTime = startTime.toLocalTimeIsoOrNull(),
        endDate = endDate?.toIsoOrNull(),
        endTime = endTime.toLocalTimeIsoOrNull(),
        accentColor = accentColor,
        emoji = emoji,
        completedAt = completedAt.toEpochMillisOrNull(),
        someday = someday,
        archivedAt = archivedAt.toEpochMillisOrNull(),
        isPinned = isPinned,
        recurrenceRule = recurrence?.let { StableJson.encodeToString(RecurrenceSpec.serializer(), it) },
        seriesId = seriesId?.value,
        workflowState = workflowState.name,
        aiSuppressedTagIds =
            StableJson.encodeToString(
                SetSerializer(String.serializer()),
                aiSuppressedTagIds.map { it.value }.toSet(),
            ),
        estimateMinutes = estimateMinutes,
        createdAt = createdAt.toEpochMillis(),
        updatedAt = updatedAt.toEpochMillis(),
        userId = userId.value,
        outgoingLinks = outgoingLinks,
        sync = SyncColumns(serverVersion = serverVersion, hlc = hlc?.encoded),
    )

/**
 * The value the links column carries when nothing wrote them.
 *
 * A row that has never had a link carries this; a row that had one carries the
 * links, and the writer that owns them decides.
 */
private const val EMPTY_LINKS = "[]"

/**
 * The links a description implies, as the column carries them.
 *
 * One derivation, two callers: the mapper that writes the row and the write
 * that rewrites the links of a row that is already there. Two derivations would
 * be two truths about the same description.
 */
internal fun linksJsonOf(
    description: String?,
    descriptionHtml: String? = null,
): String =
    (TaskDescriptionHtml.storedHtml(descriptionHtml, description) ?: description)
        ?.let { extractOutgoingLinks(it) }
        .orEmpty()
        .toLinksJson()
