package com.singularity.todo.feature.notes.domain.port

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.GenericUserScopedRepository
import com.singularity.todo.core.repository.NamespaceBoundDeletable
import com.singularity.todo.core.repository.SoftDeletable
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteColor
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.projects.domain.model.ProjectId
import kotlinx.coroutines.flow.Flow

/**
 * Single contract for notes persistence — list, search, editor CRUD, and
 * AI-tool reads. Replaces the previous pair of `NotesRepository` + `NotesStore`.
 *
 * Mutation contract returns [Result] so transport failures (DB errors) are
 * handled uniformly across list, editor, and tool callers.
 */
interface NotesRepository :
    GenericUserScopedRepository<Note, NoteId>,
    NamespaceBoundDeletable<Note, NoteId>,
    SoftDeletable<Note, NoteId> {
    /**
     * Upserts a note from a remote sync event.
     *
     * Does NOT emit [_changes] — caller is responsible for observability.
     * Used exclusively by pull handlers in [com.singularity.todo.core.sync.SyncBootstrapper].
     *
     * @return the upserted note, or throws on persistence failure
     */
    suspend fun upsert(note: Note): Note

    // ─── Domain methods ───────────────────────────────────────────────────────

    /**
     * Hard-deletes every note the active profile owns — deleted and archived
     * notes included — and reports how many rows went.
     *
     * ## Why this exists
     *
     * A sweep that enumerates [observeAll] cannot empty a profile: `observeAll`
     * reports the live notes only, so every deleted and archived note survives
     * the sweep and turns up in the next run — the previous run's state, seen by
     * the next one.
     *
     * ## What it does not do
     *
     * It touches nothing outside the active profile: the scope is the current
     * profile's scoped user id, which is what every row of that profile
     * carries.
     *
     * @return the number of rows removed.
     */
    suspend fun deleteAllForCurrentProfile(): Result<Int>

    suspend fun deleteAllForUser(userId: UserId): Result<Int>

    /** Pinned non-deleted notes for the current user. */
    fun watchPinned(): Flow<List<Note>>

    /** Archived non-deleted notes for the current user. */
    fun watchArchived(): Flow<List<Note>>

    /** Root notes (no parent) for the current user. */
    fun watchRootNotes(): Flow<List<Note>>

    /**
     * Search notes for the current user.
     *
     * @param query the text to look for.
     * @param mode the mode the text is matched in (F6, F8) — the surface states
     *   it, so that the answer never comes from a rule the caller did not name.
     */
    fun search(
        query: String,
        mode: SearchMode,
    ): Flow<List<Note>>

    /** Creates a note with content (autosave path). Returns the saved note. */
    suspend fun createWithContent(
        id: NoteId,
        title: String,
        bodyMarkdown: String,
        bodyHtml: String,
    ): Result<NoteId>

    /** Creates a note with an initial title (quick-add path). Returns the new id. */
    suspend fun createNoteWithTitle(title: String): Result<NoteId>

    /**
     * Writes a note's content only if the stored version is still [expectedUpdatedAt].
     *
     * The predicate lives in the write, not in a read before it: a caller that reads
     * the version, checks it and then writes leaves a window in which another writer
     * commits — and the write then replaces an edit it never saw. A write that finds a
     * different version fails instead, which the caller reports as a stale change.
     *
     * @return [Result] holding the rows written; `0` means the note moved.
     */
    suspend fun updateContentIfVersion(
        id: NoteId,
        title: String,
        bodyMarkdown: String?,
        bodyHtml: String?,
        expectedUpdatedAt: Long,
    ): Result<Int>

    /** Updates title and body content (autosave path). */
    suspend fun updateContent(
        id: NoteId,
        title: String,
        bodyMarkdown: String,
        bodyHtml: String,
    ): Result<Unit>

    /**
     * Writes a note's content **and** its outgoing links in one transaction.
     *
     * The two are one fact: a note whose text is stored and whose links are not has
     * dead backlinks. They used to be two writes, and a failure of the second left the
     * first committed — which broke the writer's rule that *a failed write stored
     * nothing*: a write that was queued behind the closing write could then put older
     * text back into the store, over a text that had been committed.
     *
     * One transaction makes the rule true again: either both land or neither does.
     */
    suspend fun updateContentAndLinks(
        id: NoteId,
        title: String,
        bodyMarkdown: String,
        bodyHtml: String,
        outgoingLinks: List<String>,
    ): Result<Unit>

    /**
     * Creates a note with its content and its outgoing links in one transaction.
     *
     * @param taskId the task the note belongs to, or `null` for a note that belongs to
     *   no task.
     */
    suspend fun createWithContentAndLinks(
        id: NoteId,
        title: String,
        bodyMarkdown: String,
        bodyHtml: String,
        outgoingLinks: List<String>,
        taskId: com.singularity.todo.feature.tasks.domain.model.TaskId? = null,
    ): Result<Unit>

    /** Archives a note. */
    suspend fun archive(id: NoteId): Result<Unit>

    /** Unarchives a note. */
    suspend fun unarchive(id: NoteId): Result<Unit>

    /** Pins or unpins a note. */
    suspend fun setPinned(
        id: NoteId,
        pinned: Boolean,
    ): Result<Unit>

    /** Sets note color. */
    suspend fun setColor(
        id: NoteId,
        color: NoteColor?,
    ): Result<Unit>

    /** Sets sort order. */
    suspend fun setSortOrder(
        id: NoteId,
        sortOrder: Int,
    ): Result<Unit>

    /** Updates the outgoing links column for a note. Called after each save. */
    suspend fun setOutgoingLinks(
        id: NoteId,
        links: List<String>,
    ): Result<Unit>

    // ─── Templates ───────────────────────────────────────────────────────────────

    /** Watches all template notes (kind = Template) for the current user. */
    fun watchTemplates(): Flow<List<Note>>

    /** Watches all daily notes within a date range (for calendar navigation). */
    fun watchDailyNotesInRange(
        from: String,
        to: String,
    ): Flow<List<Note>>

    /** Returns the daily note for [dateKey] (ISO date string), optionally scoped to [projectId], or null if none exists. */
    suspend fun getDailyNote(
        dateKey: String,
        projectId: ProjectId? = null,
    ): Note?

    /**
     * Creates a new note from a template.
     * Copies the template's title, bodyMarkdown, bodyHtml, and color.
     * @return the newly created note's id.
     */
    suspend fun createFromTemplate(
        templateId: NoteId,
        targetTitle: String,
        targetDateKey: String?,
    ): Result<NoteId>

    /**
     * Saves a note as a template (changes kind to Template).
     */
    suspend fun saveAsTemplate(id: NoteId): Result<Unit>

    /**
     * Creates a daily note for [dateKey], optionally seeded from [fromTemplateId].
     * If a daily note for that date already exists, returns its id.
     */
    suspend fun getOrCreateDailyNote(
        dateKey: String,
        projectId: ProjectId? = null,
        fromTemplateId: NoteId? = null,
    ): Result<NoteId>

    // ─── Task-linked notes ────────────────────────────────────────────────────

    /**
     * Watches notes **attached** to a specific task.
     *
     * The attachment is structural: it is the `task_id` column, written once when the
     * note is created. A note that merely *links* to the task from its body is not
     * attached to it — such a link surfaces in the task's "Linked" card instead.
     *
     * @see createForTask
     */
    fun watchForTask(taskId: com.singularity.todo.feature.tasks.domain.model.TaskId): Flow<List<Note>>

    /**
     * Watches the newest **plain** notes attached to [taskId], at most [limit].
     *
     * Distinct from [watchForTask] on purpose: that one is the logbook's read and answers
     * with every attached note of any kind, bounded before anything can be filtered out.
     * A caller that wants a plain note — a brief — has to ask for it in the statement,
     * or a task with enough newer daily notes reports having none.
     */
    fun watchPlainAttachedToTask(
        taskId: com.singularity.todo.feature.tasks.domain.model.TaskId,
        limit: Int,
    ): Flow<List<Note>>

    /**
     * Watches the notes attached to the tasks of one project, newest first.
     *
     * The membership is the project's own tasks, decided by the store: a caller
     * names the project, not a list of task ids. The page is bounded by [limit] —
     * the read is bounded, not the caller's memory — so a project with a thousand
     * attached notes still costs one small read.
     *
     * @param projectId the project whose tasks' notes are asked for.
     * @param limit how many notes the page carries at most.
     */
    fun watchForProject(
        projectId: ProjectId,
        limit: Int,
    ): Flow<List<Note>>

    /**
     * Counts the notes attached to the tasks of one project.
     *
     * The count behind the page [watchForProject] returns: it is what lets a
     * caller say that the page is cut instead of implying that it is everything.
     */
    suspend fun countForProject(projectId: ProjectId): Int

    /**
     * Watches the notes attached **directly** to [projectId], newest first.
     *
     * The attachment is the `project_id` column, written once when the note is
     * created — the same structural rule [watchForTask] follows for tasks. It is
     * *not* [watchForProject], which answers a different question: the notes of the
     * project's tasks.
     *
     * @param limit how many notes the page carries at most.
     */
    fun watchAttachedToProject(
        projectId: ProjectId,
        limit: Int,
    ): Flow<List<Note>>

    /**
     * Watches the **Knowledge articles** attached **directly** to [projectId], newest
     * first.
     *
     * An article is a plain, non-folder note attached to the project that carries the
     * `## Sources` section — see
     * [com.singularity.todo.feature.notes.KnowledgeArticle]. One owner may own many
     * articles, and each is addressed by its own note id.
     *
     * The classification happens in the statement, before the page is cut: an older
     * article cannot disappear behind newer ordinary notes. The page is bounded by
     * [limit], and the order is deterministic — newest first, then by ascending id.
     *
     * It is not [watchForProject], which answers a different question: the notes of
     * the project's *tasks*.
     *
     * @param limit how many articles the page carries at most.
     */
    fun watchKnowledgeArticlesForProject(
        projectId: ProjectId,
        limit: Int,
    ): Flow<List<Note>>

    /**
     * Watches the **Knowledge articles** attached **directly** to [taskId], newest
     * first.
     *
     * The same contract as [watchKnowledgeArticlesForProject], for the other owner:
     * an article of a task hangs on the task, and the notes of the task's project are
     * a different question.
     *
     * @param limit how many articles the page carries at most.
     */
    fun watchKnowledgeArticlesForTask(
        taskId: com.singularity.todo.feature.tasks.domain.model.TaskId,
        limit: Int,
    ): Flow<List<Note>>

    /**
     * Creates a new note attached to [taskId] and returns its id.
     *
     * The caller owns [id]: the editor generates it before the note exists, so the
     * draft, the navigation and the written row all speak about the same note. The
     * attachment is written here, once, and never by a content save — a content save
     * touches the content columns only.
     *
     * @return the new note's id.
     */
    suspend fun createForTask(
        id: NoteId,
        taskId: com.singularity.todo.feature.tasks.domain.model.TaskId,
        title: String,
        bodyMarkdown: String? = null,
        bodyHtml: String? = null,
    ): Result<NoteId>
}
