@file:Suppress("TooManyFunctions")

package com.singularity.todo.feature.notes.data

import com.singularity.todo.core.database.NoteDao
import com.singularity.todo.core.database.NoteEntity
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.assertCanWrite
import com.singularity.todo.core.repository.assertScopeAlive
import com.singularity.todo.core.repository.observeForCurrentUser
import com.singularity.todo.core.search.FreeTextRule
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.core.search.TextMatchPlan
import com.singularity.todo.core.sync.SyncRepository
import com.singularity.todo.core.sync.SyncableEntity
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteColor
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.NoteKind
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.notes.toEntity
import com.singularity.todo.feature.notes.toLinksJson
import com.singularity.todo.feature.notes.toNote
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.syncScopeForScopedUserId
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.search.domain.port.SearchTextIndex
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlin.time.Clock

/**
 * Room-backed production [NotesRepository].
 */
class NotesRepositoryImpl(
    private val noteDao: NoteDao,
    private val textIndex: SearchTextIndex,
    private val clock: Clock,
    private val currentUser: ProfileAwareCurrentUser,
    private val syncRepository: SyncRepository,
    private val unitOfWork: UnitOfWork,
) : NotesRepository {
    // ─── GenericUserScopedRepository ───────────────────────────────────────────

    override fun observeAll(): Flow<List<Note>> =
        currentUser.observeForCurrentUser { uid ->
            noteDao.watchAll(uid.value).map { list -> list.map { it.toNote() } }
        }

    override fun observe(id: NoteId): Flow<Note?> =
        currentUser.observeForCurrentUser { uid ->
            noteDao.watchByIdForUser(id.value, uid.value).map { it?.toNote() }
        }

    override suspend fun get(id: NoteId): Note? {
        val uid = currentUser.scopedUserId.value
        return noteDao.getByIdForUser(id.value, uid.value)?.toNote()
    }

    override suspend fun create(item: Note): Result<Note> =
        runCatchingCancellable {
            requireSingleAttachment(item)
            unitOfWork.write {
                currentUser.assertCanWrite(entityId = item.syncId, entityUserId = item.userId)
                noteDao.upsert(item.toEntity())
                item.also { syncRepository.enqueue(it).getOrThrow() }
            }
        }

    override suspend fun update(item: Note): Result<Note> =
        runCatchingCancellable {
            requireSingleAttachment(item)
            unitOfWork.write {
                currentUser.assertCanWrite(entityId = item.syncId, entityUserId = item.userId)
                // Read-before-write guard: reject updates to non-existent entities.
                // Prevents silent data loss from upsert-on-missing.
                noteDao.getByIdForUser(item.id.value, currentUser.scopedUserId.value.value)
                    ?: throw IllegalArgumentException("Note not found: ${item.id.value}")
                // Re-stamp after the guard, exactly as `create` does: the guard has just
                // established that userId is either current or anonymous, so normalising
                // anonymous -> current cannot lose information, whereas upserting the
                // caller's anonymous id verbatim would orphan the row.
                val toUpdate = item.copy(userId = currentUser.scopedUserId.value)
                noteDao.upsert(toUpdate.toEntity())
                toUpdate.also { syncRepository.enqueue(it).getOrThrow() }
            }
        }

    /**
     * A note hangs on a project or on a task, never on both.
     *
     * The tool and the planner both refuse the pair, but a note also arrives from
     * elsewhere — a remote document, a caller of the repository. Stating the rule where
     * every write passes says the invariant holds for the table, not only for the two
     * callers someone remembered to check.
     */
    private fun requireSingleAttachment(note: Note) {
        require(note.projectId == null || note.taskId == null) {
            "Note ${note.id.value} attaches to a project or to a task, not to both"
        }
    }

    private suspend fun enqueueFresh(id: NoteId) {
        val row = noteDao.getByIdForUser(id.value, currentUser.scopedUserId.value.value) ?: return
        syncRepository.enqueue(row.toNote()).getOrThrow()
    }

    // ─── Remote apply (pull handler) ────────────────────────────────────────────

    override suspend fun upsert(note: Note): Note =
        unitOfWork.write {
            currentUser.assertScopeAlive(note.userId)
            noteDao.upsert(note.toEntity())
            note
        }

    override suspend fun delete(id: NoteId): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value
                currentUser.assertScopeAlive(uid)
                val rows =
                    noteDao.softDeleteForUser(
                        id.value,
                        clock.now().toEpochMilliseconds(),
                        uid.value,
                    )
                require(rows > 0) { "Note $id not found or not owned by current user" }
                enqueueFresh(id)
            }
        }

    /**
     * Deletes the note of [id] in the namespace of [owner].
     *
     * The owner is the namespace, and it is named rather than read: the ordinary
     * delete reads the ambient identity at the moment of the call, and the profile
     * can change between the moment a caller decided which namespace it was talking
     * about and the moment the row is found. The row is then found in the namespace
     * the device works in *now*, which is another profile's row.
     *
     * Here the row is found by [owner] itself, so the delete either takes the row of
     * the namespace it names or changes nothing.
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
        id: NoteId,
        owner: UserId,
    ): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                currentUser.assertScopeAlive(owner)
                val rows =
                    noteDao.softDeleteForUser(
                        id.value,
                        clock.now().toEpochMilliseconds(),
                        owner.value,
                    )
                require(rows > 0) { "Note $id not found or not owned by $owner" }
            }
        }

    // ─── SoftDeletable ────────────────────────────────────────────────────────

    /**
     * Hard-deletes every note of the active profile, deleted and archived ones
     * included.
     *
     * ## Why the delete travels to the server as a deletion
     *
     * The rows are gone locally — that is the point of the wipe — but the server
     * still holds them, and this codebase has no tombstone: a note's deletion
     * travels as state (`deletedAt`), which is what `softDelete` pushes. So every
     * removed note is enqueued as deleted, and the server's copy says what the
     * local wipe means. Enqueueing nothing would leave the server calling them
     * live, and the next pull would bring them back.
     *
     * The snapshot is taken *before* the delete: afterwards the rows are gone and
     * there is nothing left to describe.
     */
    override suspend fun deleteAllForUser(userId: UserId): Result<Int> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = userId.value
                val doomed = noteDao.listAllForUser(uid)
                val now = clock.now()
                val removed = noteDao.deleteAllForUser(uid)
                // One batch, one pass: the per-entity path wrote the sync clock to
                // disk for every note it removed.
                val tombstones: List<SyncableEntity> =
                    doomed.map { row ->
                        val note = row.toNote()
                        note.copy(deletedAt = note.deletedAt ?: now)
                    }
                syncRepository.enqueue(tombstones, syncScopeForScopedUserId(userId)).getOrThrow()
                removed
            }
        }

    override suspend fun deleteAllForCurrentProfile(): Result<Int> = deleteAllForUser(currentUser.scopedUserId.value)

    override suspend fun restore(id: NoteId): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val rows =
                    noteDao.restoreForUser(
                        id.value,
                        clock.now().toEpochMilliseconds(),
                        currentUser.scopedUserId.value.value,
                    )
                require(rows > 0) { "Note $id not found or not owned by current user" }
                enqueueFresh(id)
            }
        }

    // ─── Domain methods ───────────────────────────────────────────────────────

    override fun watchPinned(): Flow<List<Note>> =
        currentUser.observeForCurrentUser { uid ->
            noteDao.watchPinned(uid.value).map { list -> list.map { it.toNote() } }
        }

    override fun watchArchived(): Flow<List<Note>> =
        currentUser.observeForCurrentUser { uid ->
            noteDao.watchArchived(uid.value).map { list -> list.map { it.toNote() } }
        }

    override fun watchRootNotes(): Flow<List<Note>> =
        currentUser.observeForCurrentUser { uid ->
            noteDao.watchRootNotes(uid.value).map { list -> list.map { it.toNote() } }
        }

    /**
     * The notes that carry the text, in the mode the caller states.
     *
     * The word mode is answered by the index — the same port the search screen
     * asks, so that the two answers cannot drift apart. The contains mode the
     * index cannot answer at all (it stores words, not character positions), so
     * the notes are read and matched in memory, the same answer the search
     * screen gives.
     */
    override fun search(
        query: String,
        mode: SearchMode,
    ): Flow<List<Note>> {
        val rule = FreeTextRule.singleTerm(query)
        return when (rule.plan(mode)) {
            is TextMatchPlan.Narrowed -> {
                textIndex
                    .observeNotes(rule.indexQuery(mode))
                    .map { rows -> rows.map { it.record } }
            }

            TextMatchPlan.BroadScan -> {
                currentUser.observeForCurrentUser { uid ->
                    noteDao.watchAll(uid.value).map { notes ->
                        notes
                            .map { it.toNote() }
                            .filter { note -> mode.matches(note, query) }
                            // The same order the index answers in: the most recently
                            // updated first. The two modes answer the same question,
                            // and they answer it in the same order.
                            .sortedByDescending { note -> note.updatedAt }
                    }
                }
            }
        }
    }

    override suspend fun createWithContent(
        id: NoteId,
        title: String,
        bodyMarkdown: String,
        bodyHtml: String,
    ): Result<NoteId> =
        runCatchingCancellable {
            createNoteRow(newNoteEntity(currentUser, clock, id, title, bodyMarkdown, bodyHtml, null))
        }

    /** Writes a whole note row and queues it for sync — the "create" primitive. */
    private suspend fun createNoteRow(entity: NoteEntity): NoteId {
        val id = NoteId(entity.id)
        unitOfWork.write {
            noteDao.upsert(entity)
            enqueueFresh(id)
        }
        return id
    }

    override suspend fun createNoteWithTitle(title: String): Result<NoteId> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value
                val id =
                    NoteId(
                        com.singularity.todo.core.ids
                            .nextId(),
                    )
                val now = clock.now().toEpochMilliseconds()
                noteDao.upsert(
                    NoteEntity(
                        id = id.value,
                        userId = uid.value,
                        title = title,
                        bodyMarkdown = null,
                        bodyHtml = null,
                        kind = NoteKind.Plain,
                        parentNoteId = null,
                        isPinned = false,
                        pinnedAt = null,
                        color = null,
                        sortOrder = 0,
                        wordCount = 0,
                        charCount = 0,
                        createdAt = now,
                        updatedAt = now,
                        deletedAt = null,
                        archivedAt = null,
                    ),
                )
                enqueueFresh(id)
                id
            }
        }

    override suspend fun updateContentIfVersion(
        id: NoteId,
        title: String,
        bodyMarkdown: String?,
        bodyHtml: String?,
        expectedUpdatedAt: Long,
    ): Result<Int> =
        runCatchingCancellable {
            unitOfWork.write {
                // The counts describe the body that was written. A body-only update
                // clears the markdown projection and leaves HTML, so counting the
                // markdown alone would report an empty note — one word count for the
                // note and another for what the reader sees.
                val markdown = bodyMarkdown.orEmpty().ifBlank { bodyHtml.orEmpty() }
                // The new version advances *strictly* past the one being replaced. A
                // write inside the same millisecond would otherwise stamp the version it
                // just matched, and the next change written against that version would
                // pass a guard that should have refused it.
                val now = clock.now().toEpochMilliseconds()
                val rows =
                    noteDao.updateContentIfVersion(
                        id = id.value,
                        title = title,
                        markdown = bodyMarkdown,
                        html = bodyHtml,
                        wordCount = markdown.split(Regex("\\s+")).count { it.isNotBlank() },
                        charCount = markdown.length,
                        updatedAt = maxOf(now, expectedUpdatedAt + 1),
                        expectedUpdatedAt = expectedUpdatedAt,
                        userId = currentUser.scopedUserId.value.value,
                    )
                // A row that did not match the version is a note somebody else moved. The
                // caller decides what that means; this returns the count rather than
                // throwing, so "stale" and "storage failure" stay separate answers.
                if (rows > 0) enqueueFresh(id)
                rows
            }
        }

    override suspend fun updateContent(
        id: NoteId,
        title: String,
        bodyMarkdown: String,
        bodyHtml: String,
    ): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val wordCount = bodyMarkdown.split(Regex("\\s+")).count { it.isNotBlank() }
                val rows =
                    noteDao.updateContentForUser(
                        id = id.value,
                        title = title,
                        markdown = bodyMarkdown,
                        html = bodyHtml,
                        wordCount = wordCount,
                        charCount = bodyMarkdown.length,
                        updatedAt = clock.now().toEpochMilliseconds(),
                        userId = currentUser.scopedUserId.value.value,
                    )
                require(rows > 0) { "Note $id not found or not owned by current user" }
                enqueueFresh(id)
            }
        }

    /**
     * The content and the links, in one transaction.
     *
     * They are one fact — a note whose text is stored and whose links are not has dead
     * backlinks — and they used to be two transactions, so a failure of the links write
     * left the content committed. That broke the writer's rule that *a failed write
     * stored nothing*, and a write queued behind the closing write could put older text
     * back into the store over a text that had been committed. One transaction makes
     * the rule true again: a failure here stores nothing at all.
     */
    override suspend fun updateContentAndLinks(
        id: NoteId,
        title: String,
        bodyMarkdown: String,
        bodyHtml: String,
        outgoingLinks: List<String>,
    ): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val wordCount = bodyMarkdown.split(Regex("\\s+")).count { it.isNotBlank() }
                val rows =
                    noteDao.updateContentForUser(
                        id = id.value,
                        title = title,
                        markdown = bodyMarkdown,
                        html = bodyHtml,
                        wordCount = wordCount,
                        charCount = bodyMarkdown.length,
                        updatedAt = clock.now().toEpochMilliseconds(),
                        userId = currentUser.scopedUserId.value.value,
                    )
                require(rows > 0) { "Note $id not found or not owned by current user" }
                val linkRows =
                    noteDao.setOutgoingLinksForUser(
                        id = id.value,
                        linksJson = outgoingLinks.toLinksJson(),
                        updatedAt = clock.now().toEpochMilliseconds(),
                        userId = currentUser.scopedUserId.value.value,
                    )
                require(linkRows > 0) { "Note $id not found or not owned by current user" }
                enqueueFresh(id)
            }
        }

    /**
     * The creation of a note with its content and its links, in one transaction.
     *
     * The links are part of the row that is created, so nothing can fail between the
     * two: the row carries its links from the start.
     */
    override suspend fun createWithContentAndLinks(
        id: NoteId,
        title: String,
        bodyMarkdown: String,
        bodyHtml: String,
        outgoingLinks: List<String>,
        taskId: TaskId?,
    ): Result<Unit> =
        runCatchingCancellable {
            val entity =
                newNoteEntity(currentUser, clock, id, title, bodyMarkdown, bodyHtml, taskId)
                    .copy(outgoingLinks = outgoingLinks.toLinksJson())
            createNoteRow(entity)
            Unit
        }

    override suspend fun archive(id: NoteId): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val rows =
                    noteDao.archiveForUser(
                        id.value,
                        clock.now().toEpochMilliseconds(),
                        currentUser.scopedUserId.value.value,
                    )
                require(rows > 0) { "Note $id not found or not owned by current user" }
                enqueueFresh(id)
            }
        }

    override suspend fun unarchive(id: NoteId): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val rows =
                    noteDao.unarchiveForUser(
                        id.value,
                        clock.now().toEpochMilliseconds(),
                        currentUser.scopedUserId.value.value,
                    )
                require(rows > 0) { "Note $id not found or not owned by current user" }
                enqueueFresh(id)
            }
        }

    override suspend fun setPinned(
        id: NoteId,
        pinned: Boolean,
    ): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val now = clock.now().toEpochMilliseconds()
                val rows =
                    noteDao.setPinnedForUser(
                        id = id.value,
                        pinned = pinned,
                        pinnedAt = if (pinned) now else null,
                        ts = now,
                        userId = currentUser.scopedUserId.value.value,
                    )
                require(rows > 0) { "Note $id not found or not owned by current user" }
                enqueueFresh(id)
            }
        }

    override suspend fun setColor(
        id: NoteId,
        color: NoteColor?,
    ): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val rows =
                    noteDao.setColorForUser(
                        id = id.value,
                        color = color?.value,
                        ts = clock.now().toEpochMilliseconds(),
                        userId = currentUser.scopedUserId.value.value,
                    )
                require(rows > 0) { "Note $id not found or not owned by current user" }
                enqueueFresh(id)
            }
        }

    override suspend fun setSortOrder(
        id: NoteId,
        sortOrder: Int,
    ): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val rows =
                    noteDao.setSortOrderForUser(
                        id = id.value,
                        sortOrder = sortOrder,
                        ts = clock.now().toEpochMilliseconds(),
                        userId = currentUser.scopedUserId.value.value,
                    )
                require(rows > 0) { "Note $id not found or not owned by current user" }
                enqueueFresh(id)
            }
        }

    override suspend fun setOutgoingLinks(
        id: NoteId,
        links: List<String>,
    ): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                // Structural guard: DAO filter already restricts to current user's note (by scopedUserId).
                // assertCanWrite is called for consistency with the write-pipeline audit checklist.
                currentUser.assertCanWrite(entityId = id.value, entityUserId = currentUser.scopedUserId.value)
                val rows =
                    noteDao.setOutgoingLinksForUser(
                        id = id.value,
                        linksJson = links.toLinksJson(),
                        updatedAt = clock.now().toEpochMilliseconds(),
                        userId = currentUser.scopedUserId.value.value,
                    )
                require(rows > 0) { "Note $id not found or not owned by current user" }
                enqueueFresh(id)
            }
        }

    // ─── Templates and daily notes ────────────────────────────────────────────────

    override fun watchTemplates(): Flow<List<Note>> =
        currentUser.observeForCurrentUser { uid ->
            noteDao.watchTemplates(uid.value).map { list -> list.map { it.toNote() } }
        }

    override fun watchDailyNotesInRange(
        from: String,
        to: String,
    ): Flow<List<Note>> =
        currentUser.observeForCurrentUser { uid ->
            noteDao.watchDailyNotesInRange(uid.value, from, to).map { list -> list.map { it.toNote() } }
        }

    override suspend fun getDailyNote(
        dateKey: String,
        projectId: ProjectId?,
    ): Note? {
        val uid = currentUser.scopedUserId.value
        return noteDao.getDailyNoteForProject(uid.value, dateKey, projectId?.value)?.toNote()
    }

    override suspend fun createFromTemplate(
        templateId: NoteId,
        targetTitle: String,
        targetDateKey: String?,
    ): Result<NoteId> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value
                val template =
                    noteDao.getByIdForUser(templateId.value, uid.value)
                        ?: throw IllegalArgumentException("Template not found: $templateId")
                val now = clock.now().toEpochMilliseconds()
                val newId =
                    NoteId(
                        com.singularity.todo.core.ids
                            .nextId(),
                    )
                val finalTitle = targetDateKey?.let { "$it — $targetTitle" } ?: targetTitle
                noteDao.upsert(
                    NoteEntity(
                        id = newId.value,
                        userId = uid.value,
                        title = finalTitle,
                        bodyMarkdown = template.bodyMarkdown,
                        bodyHtml = template.bodyHtml,
                        isFolder = false,
                        kind = if (targetDateKey != null) NoteKind.Daily else NoteKind.Plain,
                        parentNoteId = null,
                        isPinned = false,
                        pinnedAt = null,
                        color = template.color,
                        sortOrder = 0,
                        wordCount = template.bodyMarkdown?.split(Regex("\\s+"))?.count { it.isNotBlank() } ?: 0,
                        charCount = template.bodyMarkdown?.length ?: 0,
                        createdAt = now,
                        updatedAt = now,
                        deletedAt = null,
                        archivedAt = null,
                    ),
                )
                enqueueFresh(newId)
                newId
            }
        }

    override suspend fun saveAsTemplate(id: NoteId): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val rows =
                    noteDao.setKindForUser(
                        id = id.value,
                        kind = NoteKind.Template.name,
                        ts = clock.now().toEpochMilliseconds(),
                        userId = currentUser.scopedUserId.value.value,
                    )
                require(rows > 0) { "Note $id not found or not owned by current user" }
                enqueueFresh(id)
            }
        }

    override suspend fun getOrCreateDailyNote(
        dateKey: String,
        projectId: ProjectId?,
        fromTemplateId: NoteId?,
    ): Result<NoteId> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            // Read before the transaction opens. This branch returns without writing
            // anything, and an early return from inside the unit of work would have to
            // cross a non-inline boundary — so the check stays out here.
            val existing = noteDao.getDailyNoteForProject(uid.value, dateKey, projectId?.value)
            if (existing != null) {
                return@runCatchingCancellable NoteId.fromString(existing.id)
            }
            unitOfWork.write {
                val now = clock.now().toEpochMilliseconds()
                val newId =
                    NoteId(
                        com.singularity.todo.core.ids
                            .nextId(),
                    )
                val template = fromTemplateId?.let { noteDao.getByIdForUser(it.value, uid.value) }
                noteDao.upsert(
                    NoteEntity(
                        id = newId.value,
                        userId = uid.value,
                        title = dateKey,
                        bodyMarkdown = template?.bodyMarkdown,
                        bodyHtml = template?.bodyHtml,
                        isFolder = false,
                        kind = NoteKind.Daily,
                        parentNoteId = null,
                        isPinned = false,
                        pinnedAt = null,
                        color = template?.color,
                        sortOrder = 0,
                        wordCount = template?.bodyMarkdown?.split(Regex("\\s+"))?.count { it.isNotBlank() } ?: 0,
                        charCount = template?.bodyMarkdown?.length ?: 0,
                        projectId = projectId?.value,
                        createdAt = now,
                        updatedAt = now,
                        deletedAt = null,
                        archivedAt = null,
                    ),
                )
                enqueueFresh(newId)
                newId
            }
        }

    // ─── Task-logbook ───────────────────────────────────────────────────────────────

    override fun watchForTask(taskId: TaskId): Flow<List<Note>> =
        currentUser.observeForCurrentUser { uid ->
            noteDao
                .watchByTaskForUser(taskId.value, uid.value)
                .map { list -> list.map { it.toNote() } }
        }

    override fun watchPlainAttachedToTask(
        taskId: TaskId,
        limit: Int,
    ): Flow<List<Note>> {
        // SQLite reads a negative LIMIT as "no limit". A bound that silently disappears
        // is the opposite of a bound, so the caller is told instead.
        require(limit > 0) { "A bounded read needs a positive limit, got $limit" }
        return currentUser.observeForCurrentUser { uid ->
            noteDao
                .watchPlainAttachedToTaskForUser(taskId.value, uid.value, limit)
                .map { list -> list.map { it.toNote() } }
        }
    }

    override fun watchForProject(
        projectId: ProjectId,
        limit: Int,
    ): Flow<List<Note>> =
        currentUser.observeForCurrentUser { uid ->
            noteDao
                .watchByProjectForUser(projectId.value, uid.value, limit)
                .map { list -> list.map { it.toNote() } }
        }

    override suspend fun countForProject(projectId: ProjectId): Int {
        val uid = currentUser.scopedUserId.value
        return noteDao.countByProjectForUser(projectId.value, uid.value)
    }

    override fun watchAttachedToProject(
        projectId: ProjectId,
        limit: Int,
    ): Flow<List<Note>> {
        // Same rule as the task read: a negative LIMIT means "unbounded" to SQLite.
        require(limit > 0) { "A bounded read needs a positive limit, got $limit" }
        return currentUser.observeForCurrentUser { uid ->
            noteDao
                .watchAttachedToProjectForUser(projectId.value, uid.value, limit)
                .map { list -> list.map { it.toNote() } }
        }
    }

    override fun watchKnowledgeArticlesForProject(
        projectId: ProjectId,
        limit: Int,
    ): Flow<List<Note>> {
        // Same rule as the task read: a negative LIMIT means "unbounded" to SQLite.
        require(limit > 0) { "A bounded read needs a positive limit, got $limit" }
        return currentUser.observeForCurrentUser { uid ->
            noteDao
                .watchKnowledgeArticlesForProjectForUser(projectId.value, uid.value, limit)
                .map { list -> list.map { it.toNote() } }
        }
    }

    override fun watchKnowledgeArticlesForTask(
        taskId: TaskId,
        limit: Int,
    ): Flow<List<Note>> {
        require(limit > 0) { "A bounded read needs a positive limit, got $limit" }
        return currentUser.observeForCurrentUser { uid ->
            noteDao
                .watchKnowledgeArticlesForTaskForUser(taskId.value, uid.value, limit)
                .map { list -> list.map { it.toNote() } }
        }
    }

    override suspend fun createForTask(
        id: NoteId,
        taskId: TaskId,
        title: String,
        bodyMarkdown: String?,
        bodyHtml: String?,
    ): Result<NoteId> =
        runCatchingCancellable {
            // The attachment is written once, here, with the row that carries the content.
            // A later content save touches the content columns only, so the note stays in
            // the task's logbook.
            createNoteRow(newNoteEntity(currentUser, clock, id, title, bodyMarkdown, bodyHtml, taskId))
        }
}

/**
 * The row of a brand-new note.
 *
 * Room's `@Upsert` replaces every column, so a note has to be written whole: the
 * entity carries the structural fields (`taskId`, `kind`, `createdAt`) as well as
 * the content. A note written without them loses them on the next save — which is
 * how a note attached to a task used to fall out of that task's logbook.
 *
 * It lives outside the repository so the repository stays within its size budget;
 * it takes the user and the clock rather than reading them, so it stays a pure
 * function of what it is given.
 */
private fun newNoteEntity(
    currentUser: ProfileAwareCurrentUser,
    clock: Clock,
    id: NoteId,
    title: String,
    bodyMarkdown: String?,
    bodyHtml: String?,
    taskId: TaskId?,
): NoteEntity {
    val uid = currentUser.scopedUserId.value
    val now = clock.now().toEpochMilliseconds()
    val wordCount = bodyMarkdown?.split(Regex("\\s+"))?.count { it.isNotBlank() } ?: 0
    return NoteEntity(
        id = id.value,
        userId = uid.value,
        title = title,
        bodyMarkdown = bodyMarkdown,
        bodyHtml = bodyHtml,
        kind = NoteKind.Plain,
        parentNoteId = null,
        isPinned = false,
        pinnedAt = null,
        color = null,
        sortOrder = 0,
        wordCount = wordCount,
        charCount = bodyMarkdown?.length ?: 0,
        outgoingLinks = "[]",
        taskId = taskId?.value,
        createdAt = now,
        updatedAt = now,
        deletedAt = null,
        archivedAt = null,
    )
}
