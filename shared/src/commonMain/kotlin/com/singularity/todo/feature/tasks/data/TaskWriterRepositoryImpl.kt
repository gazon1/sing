package com.singularity.todo.feature.tasks.data

import com.singularity.todo.core.database.TaskDao
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.database.toTask
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.assertCanWrite
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.sync.SyncRepository
import com.singularity.todo.core.text.TaskDescriptionHtml
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.domain.model.TagEditActor
import com.singularity.todo.feature.tasks.domain.logic.TaskCrossRefDecisions
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesDecisions
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesInvariants
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesShape
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.model.TaskSharedField
import com.singularity.todo.feature.tasks.freshTask
import com.singularity.todo.feature.tasks.freshTasks
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlin.time.Clock

/**
 * The writes of task rows and of series — the row, its links, its tags, the repair
 * around its series and the patch that describes it.
 *
 * ## Why this is a class of its own
 *
 * These writes are one concern — *how a row lands in the database* — and they have
 * grown into a class of their own. The repository that exposes them is the port's
 * shape: it reads, it observes, and it forwards the writes to here. Keeping the
 * writes together means the transaction, the guard and the patch are written once,
 * and the repository stays about the port rather than about the persistence.
 *
 * ## Why the name ends in `RepositoryImpl`
 *
 * The name is not decoration. The rules that keep a row and the patch that describes
 * it together — `SyncedWriteEnqueuesTest`, `SyncWriteIsAtomicTest` and
 * `EnqueueSiteIsScannedTest` — read the `feature` data files whose name ends in
 * the `RepositoryImpl` suffix, and
 * `EnqueueSiteIsScannedTest` fails a file that writes rows and enqueues patches
 * without being one of them: *a file the rules cannot see is a file the rules cannot
 * fail*. A writer that enqueues its own patches therefore has to live in a file the
 * rules scan, and the name is what puts it there. It implements no port: the port's
 * implementation is [TaskRepositoryImpl], and this is the write side it forwards to.
 *
 * ## The transaction belongs here
 *
 * Every write that reads before it writes does the read inside the transaction that
 * writes it. The database serialises write transactions, so a reader that is inside
 * the transaction sees what the writer before it wrote — and a reader that is
 * outside it sees a snapshot another writer has already replaced.
 *
 * @see com.singularity.todo.feature.tasks.domain.port.TaskRepository
 */
internal class TaskWriterRepositoryImpl(
    private val taskDao: TaskDao,
    private val currentUser: ProfileAwareCurrentUser,
    private val syncRepository: SyncRepository,
    private val unitOfWork: UnitOfWork,
    private val clock: Clock,
) {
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
     *
     * @param workSource the row the series is realigned to. The row that was
     *   written is the default: it says what the work is now. A caller that
     *   *decided* which row says that — a write that edited an occurrence and
     *   left the work alone — passes that row instead, so the repair follows
     *   the work rather than the edit. See [TaskSeriesShape.workSourceOf].
     */
    suspend fun writeTask(
        item: Task,
        workSource: Task? = null,
    ): Task {
        currentUser.assertCanWrite(entityId = item.syncId, entityUserId = item.userId)
        // Read-before-write guard: reject updates to non-existent entities.
        // Prevents silent data loss from upsert-on-missing.
        taskDao.getByIdForUser(item.id.value, currentUser.scopedUserId.value.value)
            ?: throw IllegalArgumentException("Task not found: ${item.id.value}")
        TaskSeriesShape.requireRuleLivesInSeries(item)
        // Re-stamp after the guard, exactly as `create` does: the guard has just
        // established that userId is either current or anonymous, so normalising
        // anonymous -> current cannot lose information, whereas upserting the
        // caller's anonymous id verbatim would orphan the row.
        val toUpdate = item.copy(userId = currentUser.scopedUserId.value)
        taskDao.upsert(toUpdate.toEntity())
        saveOutgoingLinks(
            toUpdate.id,
            toUpdate.description,
            toUpdate.descriptionHtml,
            toUpdate.updatedAt.toEpochMilliseconds(),
        )
        // The tags are NOT written here, and that is a rule rather than an
        // omission. The tags live in the cross-ref table, and the task this
        // path is given was read through `get()` — which does not load them,
        // because the caller that reads a task to edit it is not the caller
        // that sets its tags. Writing them here would take the emptiness of
        // the read for the truth about the work and strip the tags off the
        // task.
        //
        // The tags are changed by `setTags`, which is the one path that knows
        // what they should be. If `get()` ever starts loading them, this
        // comment is the thing that has to be read again.
        realignSeries(workSource ?: toUpdate)
        return toUpdate.normalizedDescription()
    }

    /**
     * The whole-row write of the generic update: the row the caller holds,
     * written as it is.
     *
     * The membership of the row may not change. A membership change is not an
     * edit of a row: it is a change of the series, and the series operations
     * read the series inside the transaction and decide on it as a whole (see
     * [startRecurringSeries], [adoptIntoSeries], [detachFromSeries] and
     * [detachRowsFromSeries]). A row that left its series here would leave
     * the rest of the series behind without a decision — a series of one that
     * the database cannot explain.
     *
     * The row is read inside the transaction that writes it, so the comparison
     * is against the row as the database holds it *now*: another writer that
     * changed the membership of the row in between is refused here, not
     * overwritten.
     */
    suspend fun writeWholeRow(item: Task): Task {
        currentUser.assertCanWrite(entityId = item.syncId, entityUserId = item.userId)
        // The row is read *with* its cross-refs, so that the claim about them
        // can be compared with the truth: a row read without them carries an
        // emptiness that says nothing about the work.
        val before =
            taskDao.freshTask(item.id.value, currentUser.scopedUserId.value)
                ?: throw IllegalArgumentException("Task not found: ${item.id.value}")
        TaskSeriesDecisions.requireMembershipUnchanged(before, item)
        // The rule of a series is a shared field too: a generic write edits one
        // row and cannot re-plan the series the row belongs to. A row that kept
        // its membership and changed its rule would leave the series with the
        // new rule and the old occurrences.
        TaskSeriesDecisions.requireSeriesRuleUnchanged(before, item)
        // The tags and the edges are cross-references: they live in tables of
        // their own, and this write does not carry them. A row that claims
        // other ones would be written without them, and the caller would
        // believe the claim landed. The operations that write them are
        // `setTags` and `setDependencies`.
        TaskCrossRefDecisions.requireNoCrossRefClaim(before, item)
        return writeTask(item)
    }

    /**
     * The single-row read-modify-write: the row is read inside the transaction that
     * writes it, so the transform sees the row as the database holds it *now*.
     *
     * A transform that returns the row it was given is a no-op: nothing is written
     * and no patch is enqueued, so a settled row does not look edited on every pass.
     */
    suspend fun updateWith(
        id: TaskId,
        transform: (Task) -> Task,
    ): Result<Task> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value
                // The read is *inside* the transaction that writes the row, so it
                // cannot be interleaved with another writer's write: the database
                // serialises write transactions, and this read sees what the writer
                // before it wrote. A read outside the transaction is what loses the
                // other writer's field — see ADR
                // `2026-12-02-the-repository-transaction-owns-the-task-write`.
                // The row is read *with* its cross-refs. The tags and the edges
                // are shared fields of a series, and a row read without them
                // cannot be compared with the row the write produces: the
                // emptiness of the read would read as a change of the work.
                val current =
                    taskDao.freshTask(id.value, uid)
                        ?: throw AppError.NotFound("Task $id not found", code = "task.not_found")
                val updated = transform(current)
                require(updated.id == id) {
                    "A task update cannot change the addressed task ID: $id -> ${updated.id}"
                }
                // The membership of a row is not an edit of that row: it is a
                // change of the series, and the series operations are the ones
                // that decide on it. A row that left its series through this
                // write would leave the rest of the series behind without a
                // decision — a series of one that the database cannot explain.
                TaskSeriesDecisions.requireMembershipUnchanged(current, updated)
                // The rule of a series is a shared field too: the transform
                // edits one row and cannot re-plan the series the row belongs
                // to, so the rule may not change here.
                TaskSeriesDecisions.requireSeriesRuleUnchanged(current, updated)
                // The tags and the edges are cross-references: they live in
                // tables of their own, and this write does not carry them. The
                // transform saw the row *with* them, so a difference is a
                // change the caller decided — and the operations that write
                // them are `setTags` and `setDependencies`.
                TaskCrossRefDecisions.requireCrossRefsUnchanged(current, updated)
                if (updated == current) return@write current
                // The row the series is realigned to is chosen here, and it is
                // chosen over the whole series: an edit of an occurrence must
                // not make that occurrence the work. See ADR
                // `2026-12-05-the-row-update-asks-which-row-the-work-is`.
                val workSource = seriesWorkSource(taskDao, uid, updated)
                val written = writeTask(updated, workSource = workSource)
                // The patch is enqueued here, in the transaction that wrote the row:
                // the row and the patch that describes it commit together.
                enqueueFresh(written.id)
                written
            }
        }

    /**
     * The start of a recurring series: a row that stands alone becomes the first
     * member of a new series and carries the rule the series repeats by.
     *
     * This is an operation of its own because the generic update refuses to
     * change the membership of a row: a membership change is a change of the
     * series, and the series operations read the series inside the transaction
     * and decide on it as a whole (see
     * [TaskSeriesDecisions.requireMembershipUnchanged]).
     *
     * The row is read inside the transaction that writes it, so the decision is
     * made on the row as the database holds it *now*. A row that already carries
     * a series id is another writer's series — it is refused, and the refusal
     * is the write: two series around one row are two stories about one piece
     * of work.
     */
    suspend fun startRecurringSeries(
        taskId: TaskId,
        seriesId: TaskSeriesId,
        rule: RecurrenceSpec,
    ): Task =
        unitOfWork.write {
            val uid = currentUser.scopedUserId.value
            val current =
                taskDao.freshTask(taskId.value, uid)
                    ?: throw AppError.NotFound("Task $taskId not found", code = "task.not_found")
            val held = current.seriesId
            if (held != null) {
                throw IllegalStateException(
                    "Task ${taskId.value} is already in a series: ${held.value}",
                )
            }
            val started =
                writeTask(
                    current.copy(
                        seriesId = seriesId,
                        recurrence = rule,
                        updatedAt = clock.now(),
                    ),
                )
            // The patch is enqueued here, in the transaction that wrote the row:
            // the row and the patch that describes it commit together.
            enqueueFresh(started.id)
            started
        }

    /**
     * Writes a batch of tasks as one series write — the rows, their tags, the repair
     * around the series and the patches, all in one unit of work.
     *
     * The caller is inside a transaction. A caller that had to read the rows first
     * reads them through [updateSeries], which reads them inside the same transaction.
     *
     * The patches that describe the rows are enqueued by the caller, in that same
     * transaction — the rows and the patches that describe them commit together.
     *
     * @param workSource the row whose shared fields the batch must carry. The default
     *   is the batch's own source ([TaskSeriesShape.sourceOf]) — right for a caller
     *   that writes the rows it holds. A caller that *decided* which row is the work
     *   from a different set of rows passes that row: the alignment must not
     *   re-derive the source from the batch, because the batch no longer carries the
     *   information the choice was made from — the occurrence timestamps it kept are
     *   not the work's fields. `mergeSeries` is that caller: it chose the
     *   destination's source from the destination series alone, and a joined row
     *   that happens to be the newest row in the batch must not become the work.
     *   The parameter is bound, and the rule is two-sided on purpose: the batch must
     *   be one series, and [workSource] must be either a row the database already
     *   holds in that series — an occurrence-only edit answers with one row and is
     *   still aligned to a canonical member it did not name — or a row of the batch
     *   itself. Neither half alone is right: requiring batch membership breaks the
     *   occurrence-only edit, and requiring stored membership alone removes the row
     *   this very call is writing. A source for a batch of tasks that stand alone is
     *   refused, because it would align unrelated tasks to one of them.
     */
    suspend fun writeSeriesBatch(
        tasks: List<Task>,
        workSource: Task? = null,
    ): List<Task> {
        val currentUid = currentUser.scopedUserId.value
        // A batch that claims to be one series but carries two series ids is a
        // mistake in the caller, and a mistake that is written is a series that
        // cannot be described. The members are aligned to the first one before
        // they are written, so a batch that drifted apart is repaired rather than
        // written as two stories.
        require(TaskSeriesShape.isOneSeriesOrStandalone(tasks)) {
            "A series write carries more than one series id: ${tasks.map { it.seriesId }}"
        }
        val aligned =
            if (workSource != null) {
                // A source is only meaningful for a real series: `isOneSeries` answers
                // true for a batch that carries no series id at all, so it alone would
                // let a caller align unrelated standalone tasks to one of them.
                //
                // The source has to be a row of *this series*, not necessarily a row of
                // the batch — an occurrence-only edit answers with one row and is still
                // aligned to the series' canonical work, which the decision did not
                // name. Membership is established against the series as the database
                // holds it, not against the `seriesId` a caller put on the object: a
                // caller can copy any row and give it this series' id, and aligning the
                // batch to a foreign row's shared fields is exactly what this bound
                // exists to refuse.
                val seriesId =
                    TaskSeriesShape.seriesIdOf(tasks)
                        ?: throw IllegalArgumentException("A work source was given for a batch that is not a series")
                val held = taskDao.getSeriesForUser(seriesId.value, currentUid.value).map { it.id }
                require(held.contains(workSource.id.value) || tasks.any { it.id == workSource.id }) {
                    "The work source ${workSource.id} is not a row of series $seriesId"
                }
                TaskSeriesInvariants.alignedTo(tasks, workSource)
            } else {
                TaskSeriesShape.alignedIfOneSeries(tasks)
            }
        aligned.forEach(TaskSeriesShape::requireRuleLivesInSeries)
        val written =
            aligned.map { item ->
                currentUser.assertCanWrite(entityId = item.syncId, entityUserId = item.userId)
                // The same guard the single-row update has: an upsert onto a missing
                // row would create it, and a series edit must never invent a member.
                taskDao.getByIdForUser(item.id.value, currentUid.value)
                    ?: throw IllegalArgumentException("Task not found: ${item.id.value}")
                val toUpdate = item.copy(userId = currentUid)
                taskDao.upsert(toUpdate.toEntity())
                saveOutgoingLinks(
                    toUpdate.id,
                    toUpdate.description,
                    toUpdate.descriptionHtml,
                    toUpdate.updatedAt.toEpochMilliseconds(),
                )
                // The tags are a shared field of a series, and they live in the
                // cross-ref table rather than in the row. A batch write that carried
                // the tags in the task but not in the database would leave the
                // series saying two different things about the work — and the merge
                // of two series is exactly the write that changes them.
                writeTags(toUpdate.id, toUpdate.tags, currentUid.value)
                toUpdate.normalizedDescription()
            }
        // The batch is a series write, and a series write repairs the series:
        // the members that were not in the batch follow the ones that were.
        // The single-row update does the same, and the asymmetry was the
        // kind of thing that reads as harmless until a partial batch left
        // the series saying two things about the work.
        //
        // The batch has a claim about the tags: it wrote them a moment ago,
        // and the repair propagates what the batch wrote. The claim is the
        // one the caller gave the batch — a batch built from a task read
        // through `get()` carries no tags, and writing that emptiness is
        // the caller's mistake, the same one the single-row write refuses.
        aligned.firstOrNull()?.let { source -> realignSeries(source, tagsClaimed = true) }
        return written
    }

    /**
     * Realigns the other rows of the series to the row that was just written.
     *
     * The fields that describe the work have to say the same thing on every row of
     * a series — otherwise "apply to all of them" has no subject. The editor writes
     * the whole series when a shared field changes, but the editor is not the only
     * writer: an MCP tool renames one occurrence, a push from another device brings
     * a row with another title. The row that was written is the row that says what
     * the work is; the others follow it.
     *
     * Only the rows that actually differ are written, so changing an occurrence — a
     * date, a completion — does not rewrite the whole series for nothing.
     *
     * @param tagsClaimed whether the writer had a claim about the tags. A writer
     *   that did not — a document that carries no `tags` key — says nothing about
     *   the tags of the other members either, so the repair leaves them alone.
     *   Without this, the arrival of a row with no tags claim would take the tags
     *   off every other member of its series: the absence of a claim about a row
     *   that is new here would read as "the work has no tags".
     */
    suspend fun realignSeries(
        source: Task,
        tagsClaimed: Boolean = true,
    ) {
        val seriesId = source.seriesId ?: return
        // The rows that are realigned are the current profile's rows: a series is
        // one account's work, and this device does not rewrite another account's
        // rows — it stores what arrived and leaves the rest of that series alone.
        val owner = currentUser.scopedUserId.value
        val uid = owner.value
        val members =
            taskDao
                .getSeriesForUser(seriesId.value, uid)
                .filter { it.id != source.id.value }
        if (members.isEmpty()) return

        val tagRefs =
            taskDao
                .listAllTagsForUser(uid)
                .groupBy { it.taskId }
                .mapValues { (_, rows) -> rows.map { TagId.fromString(it.tagId) }.toSet() }

        // The tags of the source are the ones the row carries in the database —
        // not the ones the caller happened to hold in memory. A caller that read
        // the task through `get()` holds no tags at all (they live in the
        // cross-ref table), and treating that absence as the truth would strip
        // the tags off every other member of the series.
        //
        // They come from the cross-refs this transaction has already read: a
        // Flow query is observed outside the transaction, so it cannot see the
        // tag change the transaction itself has just made.
        val sourceTags = tagRefs[source.id.value].orEmpty()
        val sourceTask = source.copy(tags = sourceTags.toList())

        // The rule lives in the domain: the members that already agree are not
        // written at all, and the ones that disagree take the source's shared
        // fields. The repository decides *when* the series is realigned; the
        // invariants object decides *what the series says* — including which
        // fields are shared, so a field added to the enumeration is covered here
        // by construction.
        //
        // A writer with no claim about the tags repairs the other fields only:
        // the tags of the members are not the source's to give away.
        val fields: Collection<TaskSharedField> =
            if (tagsClaimed) {
                TaskSharedField.entries
            } else {
                TaskSharedField.entries - TaskSharedField.Tags
            }
        val memberTasks =
            members.map { member ->
                member.toTask(tags = tagRefs[member.id].orEmpty().toList())
            }
        val realigned = TaskSeriesInvariants.membersToRealign(memberTasks, sourceTask, fields)
        if (realigned.isEmpty()) return

        // The rows and the patches that describe them commit together. A row that
        // says one thing and a patch that says another is the divergence this
        // function exists to prevent, and the two halves of the write have to be
        // one unit of work for that to hold.
        unitOfWork.write {
            for (member in realigned) {
                val memberId = member.id.value
                // The guard before the write: the whole-row upsert carries no
                // owner in its query, so the guard is what says the row may be
                // rewritten by this profile.
                currentUser.assertCanWrite(entityId = memberId, entityUserId = member.userId)
                // The repaired row is stamped with the time of the repair, and
                // never earlier than the stamp the member already had: a member
                // that was edited later than the source keeps its newer time, so
                // the push cannot carry a stale one and lose that edit.
                val repairedAt = maxOf(member.updatedAt, clock.now())
                val stamped = member.copy(updatedAt = repairedAt)
                // The member's row carries the *source's* links: the repair makes the
                // members of a series say the same thing about the work, and the
                // source is what they say it now. The mapper derives the links from
                // the task's own description, which is not what this row carries.
                taskDao.upsert(
                    stamped.toEntity(outgoingLinks = linksJsonOf(source.description, source.descriptionHtml)),
                )
                saveOutgoingLinks(
                    member.id,
                    source.description,
                    source.descriptionHtml,
                    repairedAt.toEpochMilliseconds(),
                )
                val memberTags = tagRefs[memberId].orEmpty()
                if (tagsClaimed && memberTags != sourceTags) {
                    memberTags.forEach { tagId -> taskDao.removeTagRefForUser(memberId, tagId.value, uid) }
                    sourceTags.forEach { tagId -> taskDao.upsertTagCrossRefForUser(memberId, tagId.value, uid) }
                }
                enqueueFresh(member.id)
            }
        }
    }

    /**
     * Writes the tags of [task] over the tags the row carries.
     *
     * The tags live in the cross-ref table rather than in the row, so a write that
     * carried them only in the task would leave the database saying something else
     * about the work than the task does — and for a series that is the divergence
     * this whole feature exists to prevent.
     */
    suspend fun writeTags(
        id: TaskId,
        tags: List<TagId>,
        uid: String,
    ) {
        // The tags the row carries now are read inside the transaction that
        // writes them: a Flow query is observed outside it and cannot see the
        // change the transaction itself has made.
        val existing = taskDao.getTagIdsForUserOnce(id.value, uid).toSet()
        val wanted = tags.map { it.value }.toSet()
        if (existing == wanted) return
        existing.forEach { tagId -> taskDao.removeTagRefForUser(id.value, tagId, uid) }
        wanted.forEach { tagId -> taskDao.upsertTagCrossRefForUser(id.value, tagId, uid) }
    }

    /**
     * Writes the task's whole tag set — the cross-refs, the suppression bookkeeping and
     * the series repair around it — as one unit of work.
     *
     * The set is read once, inside the transaction that writes it: a Flow is observed
     * outside the transaction and cannot see what the transaction itself has written, so
     * the delta would be computed from a set another writer has already replaced.
     *
     * The patch that describes the set is enqueued here, in that same transaction —
     * the set and the patch that describes it commit together. A set that did not
     * change is not enqueued: a write that changes nothing is not a claim.
     *
     * @param wanted what the set should be, given the set it is now. A replacement
     *   ignores the current set and states its own; a delta is computed from it.
     * @return whether the set changed. A write that changes nothing is not a claim,
     *   and the caller that offers an undo needs to know whether there is one.
     */
    suspend fun writeTagSet(
        taskId: TaskId,
        actor: TagEditActor,
        wanted: (Set<TagId>) -> Set<TagId>,
    ): Boolean {
        val uid = currentUser.scopedUserId.value.value
        // Touch the owning task first so a foreign id fails here rather than
        // silently "succeeding" with zero cross-refs written.
        val entity =
            taskDao.getByIdForUser(taskId.value, uid)
                ?: error("Task $taskId not found")
        val existingTagStrings = taskDao.getTagIdsForUserOnce(taskId.value, uid).toSet()
        val existingTagIds = existingTagStrings.map { TagId.fromString(it) }.toSet()

        val currentSuppressed =
            StableJson
                .decodeFromString(
                    SetSerializer(String.serializer()),
                    entity.aiSuppressedTagIds,
                ).toMutableSet()

        // Honour suppressions on the AI path: a tag the user removed by hand must not
        // come back through an AI proposal, even if the proposal names it.
        val wantedTagIds = wanted(existingTagIds)
        val effectiveNewTagIds =
            if (actor == TagEditActor.AiProposal) {
                wantedTagIds.filterNot { it.value in currentSuppressed }.toSet()
            } else {
                wantedTagIds
            }
        val removed = existingTagIds - effectiveNewTagIds
        val added = effectiveNewTagIds - existingTagIds

        // Nothing changed: the tags the row carries are the tags the caller
        // asked for. Nothing is written and nothing is pushed — a write that
        // changes nothing is not a claim, and a claim about a set that did
        // not move says nothing new. Removing a tag the task does not carry
        // lands here.
        if (removed.isEmpty() && added.isEmpty()) return false

        // Apply cross-ref changes
        existingTagStrings.forEach { tagId -> taskDao.removeTagRefForUser(taskId.value, tagId, uid) }
        effectiveNewTagIds.forEach { tagId -> taskDao.upsertTagCrossRefForUser(taskId.value, tagId.value, uid) }

        // Suppression logic only for User actor; AiProposal never touches suppressions
        if (actor == TagEditActor.User) {
            // User removing a tag → record as suppressed
            currentSuppressed.addAll(removed.map { it.value })
            // User adding a tag → clear suppression for that tag
            added.forEach { currentSuppressed.remove(it.value) }
        }
        // AiProposal: suppressions unchanged

        // Persist updated suppressions back to the entity
        val updatedEntity =
            entity.copy(
                aiSuppressedTagIds =
                    StableJson.encodeToString(
                        SetSerializer(String.serializer()),
                        currentSuppressed,
                    ),
            )
        taskDao.upsert(updatedEntity)

        // The tags are a shared field of a series: the rows of one series have to
        // carry the same ones, or "apply to all of them" is a sentence about half
        // the series. The row whose tags were just changed says what the work is
        // tagged with; the others follow it.
        val seriesId = entity.seriesId
        if (seriesId != null) {
            realignSeries(updatedEntity.toTask(tags = effectiveNewTagIds.toList()))
        }
        // The patch that describes the set is enqueued here, in the transaction that
        // wrote it: the set and the patch that describes it commit together.
        enqueueFresh(taskId)
        return true
    }

    /**
     * Writes the outgoing links of [id] and stamps the row.
     *
     * The stamp is a parameter because the caller knows which time the row
     * carries: a row that was just repaired by the series rule carries the time
     * of the repair, not the time this helper happens to read from the clock.
     */
    suspend fun saveOutgoingLinks(
        id: TaskId,
        description: String?,
        descriptionHtml: String?,
        updatedAt: Long,
    ) {
        val rows =
            taskDao.setOutgoingLinksForUser(
                id = id.value,
                linksJson = linksJsonOf(description, descriptionHtml),
                updatedAt = updatedAt,
                userId = currentUser.scopedUserId.value.value,
            )
        require(rows > 0) { "Outgoing links not written for $id — not found or not owned by current user" }
    }

    /**
     * Re-reads [id] together with its cross-refs and pushes that state to the sync
     * outbox.
     *
     * The narrow field-update methods below write through a targeted `UPDATE` /
     * cross-ref insert rather than a whole-row upsert, so the caller's copy of the
     * task is stale by the time the write lands. Re-reading is what makes the pushed
     * payload match what is actually in the database — including for deletes, which
     * propagate as state (`archivedAt`) rather than as a tombstone. `buildPatch`
     * already ships the full snapshot, so no protocol change is involved.
     *
     * The push carries the state the database holds, not the state the caller
     * held. A caller that read the task through `get()` does not load the tags
     * and the blocking edges — they live in cross-ref tables — so the task in
     * hand carries two empty collections that say nothing about the work. On the
     * wire an empty collection is a claim: "the work has no tags", "the work
     * waits for nothing". The server applies the claim, and every other device
     * loses the tags on the next pull. The same rule the local write follows —
     * the emptiness of a read is not the truth about the work — has to follow
     * the push.
     *
     * The patch is enqueued inside a unit of work of its own. A nested call joins
     * the transaction the caller is already in, so the row and the patch still
     * commit together — and the enqueue sits inside a transaction whatever the
     * caller does, which is the property `SyncWriteIsAtomicTest` watches for.
     */
    suspend fun enqueueFresh(id: TaskId) {
        val task = taskDao.freshTask(id.value, currentUser.scopedUserId.value) ?: return
        unitOfWork.write {
            syncRepository.enqueue(task).getOrThrow()
        }
    }

    /**
     * The task-and-series read-modify-write: the row and the members of its series
     * are read inside the transaction that writes them, so the membership is
     * decided on the row as the database holds it *now*.
     */
    suspend fun updateTaskOrSeries(
        taskId: TaskId,
        then: suspend (List<Task>) -> Unit,
        decide: (task: Task, members: List<Task>) -> List<Task>,
    ): Result<List<Task>> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value
                // The row is read inside the transaction that writes it, and the
                // members of its series with it. "Is this task part of a series?"
                // is a question about the row, and the row changes under the
                // screen's feet: a detach that lands between the read and the
                // write turns the answer from "yes" into "no", and a membership
                // taken from a snapshot is a membership another writer has
                // already replaced.
                val task =
                    taskDao.freshTask(taskId.value, uid)
                        ?: throw AppError.NotFound("Task $taskId not found", code = "task.not_found")
                val members = task.seriesId?.let { seriesMembers(it) }.orEmpty()
                val rows = decide(task, members)
                // The decision is the caller's answer, and the answer is bound:
                // it is about the row the caller addressed, and about the members
                // of that row's series. An answer that leaves the addressed row
                // out writes something else and reports the write as done — the
                // task the user edited is still there, unchanged. An answer that
                // reaches rows outside the series writes rows the caller never
                // looked at. A row written twice is a row the decision cannot
                // describe once — the last upsert wins and the patches go out
                // twice. All of it is refused rather than written.
                require(rows.any { it.id == task.id }) {
                    "The decision does not include the task it is about: ${task.id}"
                }
                val ids = rows.map { it.id }
                require(ids.distinct().size == ids.size) {
                    "The decision writes a row twice: $ids"
                }
                val reachable = members.mapTo(mutableSetOf()) { it.id }.apply { add(task.id) }
                require(rows.all { it.id in reachable }) {
                    "The decision reaches rows outside the series of ${task.id}: ${rows.map { it.id }}"
                }
                // The membership of the addressed row is the repository's to decide,
                // not the caller's: the row was read here, inside the transaction,
                // and the series it belongs to is the one it belongs to now. A
                // decision that changes it detaches the row behind the repository's
                // back — and the write that follows would carry a row that no
                // longer holds the series it was read with. A row leaves its series
                // through `detachFromSeries` and joins one through `adoptIntoSeries`.
                val addressed = rows.first { it.id == task.id }
                require(addressed.seriesId == task.seriesId) {
                    "The decision changes the series of ${task.id}: " +
                        "${task.seriesId} -> ${addressed.seriesId}"
                }
                // The answer is never empty: the row the caller addressed is in
                // it, and the refusal above has said so. There is no "write
                // nothing" answer here — a caller that has nothing to write
                // does not call this operation.
                //
                // The batch may be a subset of the series — an occurrence-only edit
                // answers with the addressed row alone. The canonical source of the
                // shared fields must still be chosen from the full series as it stands
                // after this write, not from that subset: a subset source can be a row
                // whose shared fields lost the race, and realigning the rest of the
                // series to it would overwrite the canonical work.
                //
                // The rule itself lives in [TaskSeriesShape.workSourceOf], so the
                // fake and the production writer cannot drift apart on it.
                val postWriteSeries = members.map { m -> rows.find { it.id == m.id } ?: m }
                val workSource = TaskSeriesShape.workSourceOf(before = members, after = postWriteSeries)
                val written = writeSeriesBatch(rows, workSource = workSource)
                // The patches are enqueued in the transaction that wrote the rows:
                // the rows and the patches that describe them commit together.
                written.forEach { enqueueFresh(it.id) }
                // The caller's own work — the recurrence re-plan — happens in this
                // transaction and not after it. A re-plan outside it plans from a
                // snapshot another writer has already replaced, and writes the
                // occurrences of a rule the series no longer carries.
                then(written)
                written
            }
        }

    /**
     * The adoption of a legacy repeating row into a series.
     *
     * The row is read inside the transaction that writes it, and the work that
     * follows the adoption — the materialisation of the window — runs in the same
     * transaction: a row that carries a series id with no occurrence in it is a
     * row no repair will ever pick up again.
     */
    suspend fun adoptIntoSeries(
        taskId: TaskId,
        seriesId: TaskSeriesId,
        then: suspend (Task) -> Unit,
    ): Result<Task> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value
                // The row is read inside the transaction that writes it, and it is
                // read with its tags: the adoption is made on the row as the
                // database holds it *now*, and the window materialised after it
                // inherits the work's tags.
                val current =
                    taskDao.freshTask(taskId.value, uid)
                        ?: throw AppError.NotFound("Task $taskId not found", code = "task.not_found")
                // A row that already carries a series id is another writer's work:
                // it is not adopted twice, and the work that follows an adoption
                // does not run for it.
                if (current.seriesId != null) return@write current
                val adopted = writeTask(current.copy(seriesId = seriesId))
                // The patch is enqueued here, in the transaction that wrote the row:
                // the row and the patch that describes it commit together.
                enqueueFresh(adopted.id)
                // The rest of the change — the window of the series — runs in this
                // transaction, so it cannot come apart from the adoption: a row that
                // carries a series id with no occurrence in it is a row no repair
                // will ever pick up again.
                then(adopted)
                adopted
            }
        }

    /**
     * The detach: the row and the members of its series are read and written in one
     * transaction, so the decision is made on the series as it stands now.
     */
    suspend fun detachFromSeries(
        taskId: TaskId,
        decide: (task: Task, members: List<Task>) -> List<Task>,
    ): Result<Task> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value
                val task =
                    taskDao.freshTask(taskId.value, uid)
                        ?: throw AppError.NotFound("Task $taskId not found", code = "task.not_found")
                // The members are read inside the transaction that writes the rows
                // that leave, so the rule is made on the series as it stands now and
                // not on the series another writer has already changed.
                val members = task.seriesId?.let { seriesMembers(it) }.orEmpty()
                val rows = decide(task, members)
                // The answer is bound before a row is written: the rows it
                // names are the addressed row and the members of its series,
                // and the ones it writes leave the series. A decision that
                // reaches further is refused, and the refusal leaves the
                // series as it was.
                TaskSeriesDecisions.requireDetachDecision(task, members, rows)
                // The rows that were actually written, not the rows the decision
                // answered with: `writeTask` normalises an anonymous owner to the
                // current user, and answering with the caller's `anonymous` id would
                // be a result the database does not hold.
                val written =
                    rows.map { row ->
                        val written = writeTask(row)
                        // The patches are enqueued in the transaction that wrote the
                        // rows: the rows and the patches that describe them commit
                        // together.
                        enqueueFresh(written.id)
                        written
                    }
                written.firstOrNull { it.id == taskId } ?: task
            }
        }

    /**
     * Archives the whole series, in one transaction.
     *
     * The member set is read *inside* the write, so a member another writer adds
     * between the read and the loop is archived with the rest — the snapshot class
     * this decision closed for the detach, the merge and the series write, and the
     * last place it was still open (#3280). Every member is written, so a series
     * that returns success has no live member left behind.
     *
     * @return the ids that were archived.
     */
    suspend fun archiveSeries(seriesId: TaskSeriesId): Result<List<TaskId>> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value
                val members = seriesMembers(seriesId)
                // A series that is not there is a mistake in the caller, and an archive
                // that reports success for it would tell the undo to restore nothing
                // while the screen said the series went away. The refusal is stated
                // once, here, and the fake answers the same way.
                require(members.isNotEmpty()) { "Series $seriesId has no members" }
                // One timestamp for the whole batch, read once: the members went away
                // together, and an undo that restores them at the same instant is one
                // action. Reading the clock per member would stamp a series archived in
                // one call with as many instants as it has rows.
                val ts = clock.now().toEpochMilliseconds()
                // The patch and the row commit together, and the undo has to put back
                // exactly what went away, so the ids are collected as they are written.
                val archived =
                    members.map { member ->
                        val rows = taskDao.softDeleteForUser(member.id.value, ts, uid.value)
                        require(rows > 0) {
                            "Task ${member.id.value} not found or not owned by current user"
                        }
                        enqueueFresh(member.id)
                        member.id
                    }
                archived
            }
        }

    /**
     * The merge: both series are read and written in one transaction, so the join
     * is made on the series as they stand now.
     */
    suspend fun mergeSeries(
        seriesId: TaskSeriesId,
        otherSeriesId: TaskSeriesId,
        decide: (members: List<Task>, others: List<Task>) -> List<Task>,
    ): Result<List<Task>> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value
                // Both series are read inside the transaction that writes the merged
                // rows: a merge made from two snapshots writes back what it read,
                // and the other writer's change is gone.
                val members =
                    taskDao.freshTasks(
                        taskDao.getSeriesForUser(seriesId.value, uid.value),
                        uid,
                    )
                val others =
                    taskDao.freshTasks(
                        taskDao.getSeriesForUser(otherSeriesId.value, uid.value),
                        uid,
                    )
                val rows = decide(members, others)
                // The answer is bound before a row is written: it is the union
                // of the two series, once each, and every row it writes
                // belongs to the series that keeps its identity. A decision
                // that drops a row, writes one twice or leaves a row behind
                // in the series that joined is refused, and the refusal takes
                // both series with it.
                TaskSeriesDecisions.requireMergeDecision(seriesId, members, others, rows)
                // The destination's source row is passed on rather than re-derived
                // from the merged batch: the choice was made from the destination
                // series, and a joined row that happens to carry the latest
                // `updatedAt` — occurrence metadata, not the work — must not become
                // the work the merged series says.
                val written = writeSeriesBatch(rows, workSource = TaskSeriesShape.sourceOf(members))
                // The patches are enqueued in the transaction that wrote the rows:
                // the rows and the patches that describe them commit together.
                written.forEach { enqueueFresh(it.id) }
                written
            }
        }

    /**
     * The members of a series, as the database holds them.
     */
    suspend fun seriesMembers(seriesId: TaskSeriesId): List<Task> {
        val currentUid = currentUser.scopedUserId.value
        return taskDao.freshTasks(
            taskDao.getSeriesForUser(seriesId.value, currentUid.value),
            currentUid,
        )
    }
}

/**
 * The row that carries the work's shared fields through the write of [updated].
 *
 * The question is the one the series write asks
 * ([TaskSeriesShape.workSourceOf]) and it is asked over the whole series: a
 * row that was edited in its occurrence must not become the work, and a row
 * that was edited in a shared field is the work.
 *
 * A row that stands alone has no series and no work source: aligning it to a
 * source would give it another row's work.
 *
 * The series is read here, before the write, so the members are the ones the
 * database holds *now* — the same moment the row itself was read.
 */
private suspend fun seriesWorkSource(
    taskDao: TaskDao,
    uid: UserId,
    updated: Task,
): Task? {
    val seriesId = updated.seriesId ?: return null
    val before = taskDao.freshTasks(taskDao.getSeriesForUser(seriesId.value, uid.value), uid)
    if (before.isEmpty()) return null
    return TaskSeriesShape.workSourceFor(before = before, updated = updated)
}

/**
 * The same task with the description pair made consistent before it is returned.
 *
 * A writer that only knows about plain text changes `description` and leaves the
 * old HTML behind; the database drops the stale HTML (see [toEntity]), and the
 * value the caller gets back must say the same thing.
 */
internal fun Task.normalizedDescription(): Task {
    val plain = TaskDescriptionHtml.storedPlain(descriptionHtml, description)
    val html = TaskDescriptionHtml.storedHtml(descriptionHtml, description)
    return if (plain == description &&
        html == descriptionHtml
    ) {
        this
    } else {
        copy(description = plain, descriptionHtml = html)
    }
}
