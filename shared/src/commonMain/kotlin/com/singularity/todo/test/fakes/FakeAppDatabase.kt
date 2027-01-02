package com.singularity.todo.test.fakes

import com.singularity.todo.core.attachments.AttachmentCleanupDao
import com.singularity.todo.core.attachments.AttachmentCleanupEntity
import com.singularity.todo.core.attachments.AttachmentDao
import com.singularity.todo.core.attachments.AttachmentEntity
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationDao
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationEntity
import com.singularity.todo.core.config.RemoteConfigCacheDao
import com.singularity.todo.core.config.RemoteConfigCacheEntity
import com.singularity.todo.core.database.AgendaViewDao
import com.singularity.todo.core.database.AgendaViewEntity
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.ChecklistDao
import com.singularity.todo.core.database.ChecklistItemEntity
import com.singularity.todo.core.database.FtsDao
import com.singularity.todo.core.database.LlmUsageDao
import com.singularity.todo.core.database.LlmUsageEntity
import com.singularity.todo.core.database.NoteDao
import com.singularity.todo.core.database.NoteEntity
import com.singularity.todo.core.database.NoteMatchRow
import com.singularity.todo.core.database.OwnerEraseDao
import com.singularity.todo.core.database.OwnerReassignDao
import com.singularity.todo.core.database.OwnerScopeDao
import com.singularity.todo.core.database.ProfileDao
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.ProjectDao
import com.singularity.todo.core.database.ProjectEntity
import com.singularity.todo.core.database.ProjectInheritedTagGroupCrossRef
import com.singularity.todo.core.database.ProjectInheritedTagGroupDao
import com.singularity.todo.core.database.ProjectMatchRow
import com.singularity.todo.core.database.ProjectReminderDao
import com.singularity.todo.core.database.ProjectReminderEntity
import com.singularity.todo.core.database.ReminderDao
import com.singularity.todo.core.database.SavedSearchDao
import com.singularity.todo.core.database.SavedSearchEntity
import com.singularity.todo.core.database.TagDao
import com.singularity.todo.core.database.TagEntity
import com.singularity.todo.core.database.TagGroupDao
import com.singularity.todo.core.database.TagGroupEntity
import com.singularity.todo.core.database.TagMatchRow
import com.singularity.todo.core.database.TaskDao
import com.singularity.todo.core.database.TaskDependencyCrossRef
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.database.TaskMatchRow
import com.singularity.todo.core.database.TaskReminderEntity
import com.singularity.todo.core.database.TaskTagCrossRef
import com.singularity.todo.core.search.SearchLimits
import com.singularity.todo.core.search.TextMatchQuery
import com.singularity.todo.core.sync.OwnerIncarnation
import com.singularity.todo.core.sync.PendingSyncDocumentRow
import com.singularity.todo.core.sync.ProfileIncarnation
import com.singularity.todo.core.sync.RemoteConfigDao
import com.singularity.todo.core.sync.RemoteConfigEntity
import com.singularity.todo.core.sync.SyncDeadLetterDao
import com.singularity.todo.core.sync.SyncDeadLetterEntity
import com.singularity.todo.core.sync.SyncOutboxDao
import com.singularity.todo.core.sync.SyncOutboxEntity
import com.singularity.todo.core.sync.SyncScope
import com.singularity.todo.core.sync.SyncShadowDao
import com.singularity.todo.core.sync.SyncShadowEntity
import com.singularity.todo.core.sync.SyncStateDao
import com.singularity.todo.core.sync.SyncStateEntity
import com.singularity.todo.core.wipe.ProfileCleanupObligationDao
import com.singularity.todo.core.wipe.ProfileCleanupObligationEntity
import com.singularity.todo.feature.ai.chat.data.ChatConversationDao
import com.singularity.todo.feature.ai.chat.data.ChatConversationEntity
import com.singularity.todo.feature.ai.chat.data.ChatMessageDao
import com.singularity.todo.feature.ai.chat.data.ChatMessageEntity
import com.singularity.todo.feature.ai.chat.data.ChatOwnerRow
import com.singularity.todo.feature.calendarSync.data.CalendarImportEventDao
import com.singularity.todo.feature.calendarSync.data.CalendarImportEventEntity
import com.singularity.todo.feature.calendarSync.data.CalendarSyncStateDao
import com.singularity.todo.feature.calendarSync.data.CalendarSyncStateEntity
import com.singularity.todo.feature.calendarSync.data.CalendarSyncTaskMapDao
import com.singularity.todo.feature.calendarSync.data.CalendarSyncTaskMapEntity
import com.singularity.todo.feature.calendarSync.data.GoogleEventShadowDao
import com.singularity.todo.feature.calendarSync.data.GoogleEventShadowEntity
import com.singularity.todo.feature.notes.KnowledgeArticle
import com.singularity.todo.feature.proposals.data.AiProposalEntity
import com.singularity.todo.feature.proposals.data.ProposalDao
import com.singularity.todo.feature.proposals.data.ProposalItemDao
import com.singularity.todo.feature.proposals.data.ProposalItemEntity
import com.singularity.todo.feature.recap.data.CompletedTaskRow
import com.singularity.todo.feature.recap.data.RecapActivityDao
import com.singularity.todo.feature.recap.data.RecapDao
import com.singularity.todo.feature.recap.data.RecapEntity
import com.singularity.todo.feature.timetracking.data.TimeEntryDao
import com.singularity.todo.feature.timetracking.data.TimeEntryEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlin.time.Instant

/**
 * In-memory implementation of the Room [AppDatabase] contract — same shape as
 * `androidx.room3.RoomDatabase`, same DAO interfaces, no Room runtime, no SQLite,
 * no mocks. Used to run ViewModels / UseCases / repositories against a real
 * (in-memory) data layer without spinning up a database.
 *
 * Each DAO delegates to a single `MutableStateFlow` so changes propagate reactively
 * to subscribers — exactly like Room's invalidation tracker.
 */
class FakeAppDatabase : AppDatabase() {
    private val _tasks = MutableStateFlow<Map<String, TaskEntity>>(emptyMap())
    private val _taskTags = MutableStateFlow<List<TaskTagCrossRef>>(emptyList())
    private val _taskDependencies = MutableStateFlow<List<TaskDependencyCrossRef>>(emptyList())
    private val _notes = MutableStateFlow<Map<String, NoteEntity>>(emptyMap())
    private val _projects = MutableStateFlow<Map<String, ProjectEntity>>(emptyMap())
    private val _tags = MutableStateFlow<Map<String, TagEntity>>(emptyMap())

    @Suppress("BackingPropertyNaming")
    private val _outbox = MutableStateFlow<Map<String, SyncOutboxEntity>>(emptyMap())

    @Suppress("BackingPropertyNaming")
    private val _deadLetter = MutableStateFlow<Map<String, SyncDeadLetterEntity>>(emptyMap())

    @Suppress("BackingPropertyNaming")
    private val _syncState = MutableStateFlow<Map<SyncScope, SyncStateEntity>>(emptyMap())

    @Suppress("BackingPropertyNaming")
    private val _syncShadow = MutableStateFlow<Map<SyncShadowKey, SyncShadowEntity>>(emptyMap())
    private val _attachments = MutableStateFlow<Map<String, AttachmentEntity>>(emptyMap())

    private val _attachmentCleanup = FakeAttachmentCleanupDao()
    private val _profileCleanupObligations = FakeProfileCleanupObligationDao()
    private val _annotations =
        MutableStateFlow<Map<String, AttachmentAnnotationEntity>>(emptyMap())
    private val _reminders =
        MutableStateFlow<Map<Pair<String, String>, com.singularity.todo.core.database.TaskReminderEntity>>(
            emptyMap(),
        )
    private val _projectReminders = MutableStateFlow<Map<Pair<String, String>, ProjectReminderEntity>>(emptyMap())
    private val _checklist = MutableStateFlow<Map<String, ChecklistItemEntity>>(emptyMap())
    private val _llmUsage = MutableStateFlow<Map<String, LlmUsageEntity>>(emptyMap())
    private val _profiles = MutableStateFlow<Map<String, ProfileEntity>>(emptyMap())

    /**
     * The profiles that were deleted.
     *
     * The profile's row is the truth about a profile's life, and a delete removes it.
     * The fake keeps the same truth in the same shape: a profile that was deleted is
     * gone, and a write that lands under it is refused — the guard the sync layer
     * puts on its own writes (a shelf row, a shadow row, a cursor).
     *
     * A profile the fake was never told about is alive: the fake database has no
     * profile table to be missing a row in, and a guard that read "gone" out of an
     * empty registry would refuse every write of every test that never seeded a
     * profile.
     */
    private val _deletedProfiles = MutableStateFlow<Set<String>>(emptySet())
    private val lifetimes = FakeIncarnations()
    private val _agendaViews = MutableStateFlow<Map<String, AgendaViewEntity>>(emptyMap())
    private val _remoteConfigs = MutableStateFlow<Map<String, RemoteConfigEntity>>(emptyMap())
    private val _remoteConfigCache = MutableStateFlow<RemoteConfigCacheEntity?>(null)
    private val _calendarSyncTaskMap = MutableStateFlow<Map<String, CalendarSyncTaskMapEntity>>(emptyMap())

    // Google Calendar sync. Keyed the way the real primary keys are — by user first —
    // so a fake that let one profile see another's row would hide exactly the bug the
    // composite key exists to prevent.
    private val _calendarSyncState =
        MutableStateFlow<Map<Triple<String, String, String>, CalendarSyncStateEntity>>(emptyMap())
    private val _googleEventShadow =
        MutableStateFlow<Map<Triple<String, String, String>, GoogleEventShadowEntity>>(emptyMap())
    private val _calendarImportEvents =
        MutableStateFlow<Map<Triple<String, String, String>, CalendarImportEventEntity>>(emptyMap())
    private val _savedSearches = MutableStateFlow<Map<String, SavedSearchEntity>>(emptyMap())
    private val _tagGroups = MutableStateFlow<Map<String, TagGroupEntity>>(emptyMap())
    private val _projectTagGroups = MutableStateFlow<List<ProjectInheritedTagGroupCrossRef>>(emptyList())

    @Suppress("BackingPropertyNaming") // Internal store, no matching public property
    private val _timeEntries = MutableStateFlow<Map<String, TimeEntryEntity>>(emptyMap())

    @Suppress("BackingPropertyNaming")
    private val _proposals = MutableStateFlow<Map<String, AiProposalEntity>>(emptyMap())

    @Suppress("BackingPropertyNaming")
    private val _proposalItems = MutableStateFlow<Map<String, ProposalItemEntity>>(emptyMap())

    @Suppress("BackingPropertyNaming")
    private val _chatConversations = MutableStateFlow<Map<String, ChatConversationEntity>>(emptyMap())

    @Suppress("BackingPropertyNaming")
    private val _chatMessages = MutableStateFlow<Map<String, ChatMessageEntity>>(emptyMap())

    @Suppress("BackingPropertyNaming") // Internal store, no matching public property
    private val _recaps = MutableStateFlow<Map<String, RecapEntity>>(emptyMap())

    /**
     * Whether the read that is happening now happens inside a read snapshot.
     *
     * The exporter reads the chat transcript in one snapshot — the two tables
     * hang off each other, so they have to be read together — and a fake that
     * cannot tell would let a test pass that should not: the archive of a
     * transcript read in two moments is a picture of two moments.
     */
    var insideReadSnapshot: Boolean = false

    /**
     * The chat reads that happened, and whether each of them was inside the
     * snapshot: the table, and the answer.
     */
    val chatReads: MutableList<Pair<String, Boolean>> = mutableListOf()

    override fun taskDao(): TaskDao =
        FakeTaskDao(_tasks, _taskTags, _taskDependencies, _tags, _projectTagGroups, _checklist)

    override fun noteDao(): NoteDao = FakeNoteDao(_notes, _tasks)

    override fun projectDao(): ProjectDao = FakeProjectDao(_projects)

    override fun tagDao(): TagDao = FakeTagDao(_tags)

    override fun ftsDao(): FtsDao = FakeFtsDao(_tasks, _notes, _projects, _tags)

    override fun syncOutboxDao(): SyncOutboxDao = FakeSyncOutboxDao(_outbox, _deadLetter)

    override fun syncDeadLetterDao(): SyncDeadLetterDao =
        FakeSyncDeadLetterDao(_deadLetter, _deletedProfiles, lifetimes)

    override fun syncStateDao(): SyncStateDao =
        FakeSyncStateDao(_syncState, _deletedProfiles, lifetimes, _outbox, _deadLetter)

    override fun syncShadowDao(): SyncShadowDao = FakeSyncShadowDao(_syncShadow, _deletedProfiles, lifetimes)

    override fun attachmentDao(): AttachmentDao = FakeAttachmentDao(_attachments)

    override fun attachmentCleanupDao(): AttachmentCleanupDao = _attachmentCleanup

    override fun profileCleanupObligationDao(): ProfileCleanupObligationDao = _profileCleanupObligations

    override fun annotationDao(): AttachmentAnnotationDao = FakeAttachmentAnnotationDao(_annotations)

    override fun reminderDao(): ReminderDao = FakeReminderDao(_reminders)

    override fun projectReminderDao(): ProjectReminderDao = FakeProjectReminderDao(_projectReminders)

    override fun checklistDao(): ChecklistDao = FakeChecklistDao(_checklist, _tasks)

    override fun llmUsageDao(): LlmUsageDao = FakeLlmUsageDao(_llmUsage)

    override fun profileDao(): ProfileDao =
        FakeProfileDao(_profiles, _deletedProfiles, lifetimes, _syncState, _syncShadow, _deadLetter, _outbox)

    override fun agendaViewDao(): AgendaViewDao = FakeAgendaViewDao(_agendaViews)

    override fun remoteConfigDao(): RemoteConfigDao = FakeRemoteConfigDao(_remoteConfigs)

    override fun remoteConfigCacheDao(): RemoteConfigCacheDao = InMemoryRemoteConfigCacheDao(_remoteConfigCache)

    override fun calendarSyncTaskMapDao(): CalendarSyncTaskMapDao = FakeCalendarSyncTaskMapDao(_calendarSyncTaskMap)

    override fun calendarSyncStateDao(): CalendarSyncStateDao = FakeCalendarSyncStateDao(_calendarSyncState)

    override fun googleEventShadowDao(): GoogleEventShadowDao = FakeGoogleEventShadowDao(_googleEventShadow)

    override fun calendarImportEventDao(): CalendarImportEventDao = FakeCalendarImportEventDao(_calendarImportEvents)

    override fun savedSearchDao(): SavedSearchDao = FakeSavedSearchDao(_savedSearches)

    override fun tagGroupDao(): TagGroupDao = FakeTagGroupDao(_tagGroups)

    override fun projectInheritedTagGroupDao(): ProjectInheritedTagGroupDao =
        FakeProjectInheritedTagGroupDao(
            _projectTagGroups,
            _projects,
        )

    override fun timeEntryDao(): TimeEntryDao = FakeTimeEntryDao(_timeEntries)

    override fun proposalDao(): ProposalDao = FakeProposalDao(_proposals, _proposalItems)

    override fun proposalItemDao(): ProposalItemDao = FakeProposalItemDao(_proposals, _proposalItems)

    override fun chatConversationDao(): ChatConversationDao =
        FakeChatConversationDao(_chatConversations, _chatMessages, this)

    override fun chatMessageDao(): ChatMessageDao = FakeChatMessageDao(_chatMessages, this)

    override fun recapDao(): RecapDao = FakeRecapDao(_recaps)

    override fun recapActivityDao(): RecapActivityDao =
        FakeRecapActivityDao(
            tasks = _tasks,
            projects = _projects,
            notes = _notes,
            timeEntries = _timeEntries,
        )

    /**
     * Makes every ownership transfer fail, the way a disk that goes away mid-write does.
     *
     * The mirror of [MapSecureStorage]'s `failWrites`, and for the same reason: the
     * recovery path — a transfer that fails *after* the account is signed in, which has
     * to put the device back on its local session — cannot be reached with a database
     * that always succeeds. The flag is checked at the first statement, so nothing has
     * moved when it throws, which is exactly the state recovery must survive.
     */
    var failReassign: Boolean = false

    override fun ownerReassignDao(): OwnerReassignDao =
        FakeOwnerReassignDao(
            failWith = { if (failReassign) error("the disk went away mid-transfer") },
            tasks = _tasks,
            projects = _projects,
            notes = _notes,
            tags = _tags,
            tagGroups = _tagGroups,
            taskReminders = _reminders,
            projectReminders = _projectReminders,
            timeEntries = _timeEntries,
            agendaViews = _agendaViews,
            chatConversations = _chatConversations,
            chatMessages = _chatMessages,
            profiles = _profiles,
            outbox = _outbox,
            deadLetter = _deadLetter,
            shadow = _syncShadow,
        )

    override fun ownerEraseDao(): OwnerEraseDao =
        FakeOwnerEraseDao(
            tasks = _tasks,
            taskTags = _taskTags,
            taskDependencies = _taskDependencies,
            checklist = _checklist,
            projects = _projects,
            projectTagGroups = _projectTagGroups,
            notes = _notes,
            tags = _tags,
            tagGroups = _tagGroups,
            taskReminders = _reminders,
            projectReminders = _projectReminders,
            timeEntries = _timeEntries,
            agendaViews = _agendaViews,
            chatConversations = _chatConversations,
            chatMessages = _chatMessages,
            profiles = _profiles,
        )

    override fun ownerScopeDao(): OwnerScopeDao =
        FakeOwnerScopeDao(
            tasks = _tasks,
            projects = _projects,
            notes = _notes,
        )

    override suspend fun clearAllTables() {
        _tasks.value = emptyMap()
        _taskTags.value = emptyList()
        _taskDependencies.value = emptyList()
        _notes.value = emptyMap()
        _projects.value = emptyMap()
        _tags.value = emptyMap()
        _outbox.value = emptyMap()
        _attachments.value = emptyMap()
        _attachmentCleanup.rows.clear()
        _annotations.value = emptyMap()
        _reminders.value = emptyMap()
        _projectReminders.value = emptyMap()
        _checklist.value = emptyMap()
        _llmUsage.value = emptyMap()
        _profiles.value = emptyMap()
        _deletedProfiles.value = emptySet()
        _agendaViews.value = emptyMap()
        _remoteConfigs.value = emptyMap()
        _remoteConfigCache.value = null
        _calendarSyncTaskMap.value = emptyMap()
        _savedSearches.value = emptyMap()
        _tagGroups.value = emptyMap()
        _projectTagGroups.value = emptyList()
        _timeEntries.value = emptyMap()
        _proposals.value = emptyMap()
        _proposalItems.value = emptyMap()
        _chatConversations.value = emptyMap()
        _chatMessages.value = emptyMap()
        _recaps.value = emptyMap()
    }

    // ─── Seed helpers ────────────────────────────────────────────────────────
    // Each is a single mutation, no fixture DSL — easier to read in test setup.

    fun seedTasks(items: List<TaskEntity>) {
        _tasks.value = items.associateBy { it.id }
    }

    /** The owner a task row is filed under, or null when there is no such task. */
    fun taskOwner(id: String): String? = _tasks.value[id]?.userId

    /** How many task rows the owner holds. Lets a test say "moved" from "did not exist". */
    fun tasksOwnedBy(owner: String): Int = _tasks.value.values.count { it.userId == owner }

    /**
     * Tag cross-references, as a list rather than keyed by anything — the table's key is
     * the pair, and the fake's child deletes filter through it by `taskId`.
     */
    fun seedTagRefs(items: List<TaskTagCrossRef>) {
        _taskTags.value = items
    }

    fun seedNotes(items: List<NoteEntity>) {
        _notes.value = items.associateBy { it.id }
    }

    fun seedProjects(items: List<ProjectEntity>) {
        _projects.value = items.associateBy { it.id }
    }

    fun seedTags(items: List<TagEntity>) {
        _tags.value = items.associateBy { it.id }
    }

    fun seedOutbox(items: List<SyncOutboxEntity>) {
        _outbox.value = items.associateBy { it.patchId }
    }

    fun seedAttachments(items: List<AttachmentEntity>) {
        _attachments.value = items.associateBy { it.id }
    }

    fun seedAnnotations(items: List<AttachmentAnnotationEntity>) {
        _annotations.value = items.associateBy { it.id }
    }

    fun seedReminders(items: List<com.singularity.todo.core.database.TaskReminderEntity>) {
        _reminders.value = items.associateBy { it.userId to it.id }
    }

    fun seedChecklist(items: List<ChecklistItemEntity>) {
        _checklist.value = items.associateBy { it.id }
    }

    fun seedLlUsage(items: List<LlmUsageEntity>) {
        _llmUsage.value = items.associateBy { it.id }
    }

    fun seedProfiles(items: List<ProfileEntity>) {
        _profiles.value = items.associateBy { it.id }
    }

    fun seedAgendaViews(items: List<AgendaViewEntity>) {
        _agendaViews.value = items.associateBy { it.id }
    }

    fun seedSavedSearches(items: List<SavedSearchEntity>) {
        _savedSearches.value = items.associateBy { it.id }
    }

    fun seedTagGroups(items: List<TagGroupEntity>) {
        _tagGroups.value = items.associateBy { it.id }
    }

    fun seedProjectTagGroups(items: List<ProjectInheritedTagGroupCrossRef>) {
        _projectTagGroups.value = items
    }

    fun seedTimeEntries(items: List<TimeEntryEntity>) {
        _timeEntries.value = items.associateBy { it.id }
    }

    /**
     * Returns a human-readable snapshot of all in-memory tables, for inclusion in
     * [FailureBundle] reports when a test fails.
     *
     * Each table is prefixed with `--- <TableName> ---` and a row count, then the
     * rows in insertion order.
     */
    fun dumpAll(): String =
        buildString {
            appendLine("=== FakeAppDatabase snapshot ===")
            appendLine()
            appendLine("--- Tasks (${_tasks.value.size} rows) ---")
            _tasks.value.values.forEach { appendLine(it) }
            appendLine()
            appendLine("--- TaskTags (${_taskTags.value.size} rows) ---")
            _taskTags.value.forEach { appendLine(it) }
            appendLine()
            appendLine("--- TaskDependencies (${_taskDependencies.value.size} rows) ---")
            _taskDependencies.value.forEach { appendLine(it) }
            appendLine()
            appendLine("--- Notes (${_notes.value.size} rows) ---")
            _notes.value.values.forEach { appendLine(it) }
            appendLine()
            appendLine("--- Projects (${_projects.value.size} rows) ---")
            _projects.value.values.forEach { appendLine(it) }
            appendLine()
            appendLine("--- Tags (${_tags.value.size} rows) ---")
            _tags.value.values.forEach { appendLine(it) }
            appendLine()
            appendLine("--- SyncOutbox (${_outbox.value.size} rows) ---")
            _outbox.value.values.forEach { appendLine(it) }
            appendLine()
            appendLine("--- Attachments (${_attachments.value.size} rows) ---")
            _attachments.value.values.forEach { appendLine(it) }
            appendLine()
            appendLine("--- Reminders (${_reminders.value.size} rows) ---")
            _reminders.value.values.forEach { appendLine(it) }
            appendLine()
            appendLine("--- ProjectReminders (${_projectReminders.value.size} rows) ---")
            _projectReminders.value.values.forEach { appendLine(it) }
            appendLine()
            appendLine("--- Checklist (${_checklist.value.size} rows) ---")
            _checklist.value.values.forEach { appendLine(it) }
            appendLine()
            appendLine("--- LlmUsage (${_llmUsage.value.size} rows) ---")
            _llmUsage.value.values.forEach { appendLine(it) }
            appendLine()
            appendLine("--- Profiles (${_profiles.value.size} rows) ---")
            _profiles.value.values.forEach { appendLine(it) }
            appendLine()
            appendLine("--- AgendaViews (${_agendaViews.value.size} rows) ---")
            _agendaViews.value.values.forEach { appendLine(it) }
            appendLine()
            appendLine("--- RemoteConfigs (${_remoteConfigs.value.size} rows) ---")
            _remoteConfigs.value.values.forEach { appendLine(it) }
            appendLine()
            appendLine("--- SavedSearches (${_savedSearches.value.size} rows) ---")
            _savedSearches.value.values.forEach { appendLine(it) }
            appendLine()
            appendLine("--- TagGroups (${_tagGroups.value.size} rows) ---")
            _tagGroups.value.values.forEach { appendLine(it) }
            appendLine()
            appendLine("--- ProjectTagGroups (${_projectTagGroups.value.size} rows) ---")
            _projectTagGroups.value.forEach { appendLine(it) }
        }
}

// ─── TaskDao ─────────────────────────────────────────────────────────────────

/**
 * The in-memory stand-in for the full-text index.
 *
 * The fake database has no index, so it answers a *query* by reading the text
 * of the records — see [matchesTextMatch]. The rule it answers with is the one
 * the real index implements, so a test that passes here is a test about the
 * behaviour and not about the fake.
 *
 * The raw surface — the methods that take a `MATCH` expression — is not
 * implemented, and says so loudly. An expression is SQL, and a fake that parsed
 * SQL to answer it would be a *second* implementation of the rule: exactly what
 * this fake exists to avoid. The semantic surface is the one a caller uses, and
 * it is the one the fake answers.
 */
private class FakeFtsDao(
    private val tasks: MutableStateFlow<Map<String, TaskEntity>>,
    private val notes: MutableStateFlow<Map<String, NoteEntity>>,
    private val projects: MutableStateFlow<Map<String, ProjectEntity>>,
    private val tags: MutableStateFlow<Map<String, TagEntity>>,
) : FtsDao {
    override fun watchTasks(
        userId: String,
        query: TextMatchQuery,
    ): Flow<List<TaskMatchRow>> =
        tasks.map { map ->
            map.values
                .filter { t ->
                    t.userId == userId && t.archivedAt == null &&
                        matchesTextMatch(query, t.title, t.description)
                }.sortedWith(compareBy({ t -> t.dueDate ?: "\uFFFF" }, { t -> !t.isPinned }))
                .map { entity -> TaskMatchRow(entity, offsets = null) }
        }

    override fun watchNotes(
        userId: String,
        query: TextMatchQuery,
    ): Flow<List<NoteMatchRow>> =
        notes.map { map ->
            map.values
                .filter { n ->
                    n.userId == userId && n.archivedAt == null && n.deletedAt == null &&
                        matchesTextMatch(query, n.title)
                }.sortedByDescending { it.updatedAt }
                .take(SearchLimits.NOTES)
                .map { entity -> NoteMatchRow(entity, offsets = null) }
        }

    override fun watchProjects(
        userId: String,
        query: TextMatchQuery,
    ): Flow<List<ProjectMatchRow>> =
        projects.map { map ->
            map.values
                .filter { p ->
                    p.userId == userId && !p.isDeleted && matchesTextMatch(query, p.name)
                }.sortedWith(compareBy({ it.sortOrder }, { it.name }))
                .map { entity -> ProjectMatchRow(entity, offsets = null) }
        }

    override fun watchTags(
        userId: String,
        query: TextMatchQuery,
    ): Flow<List<TagMatchRow>> =
        tags.map { map ->
            map.values
                .filter { t ->
                    t.userId == userId && t.deletedAt == null && matchesTextMatch(query, t.name)
                }.sortedWith(compareBy({ it.sortOrder }, { it.name }))
                .map { entity -> TagMatchRow(entity, offsets = null) }
        }

    /**
     * The tasks whose title matches [query] — the first [limit], most recently
     * updated first.
     *
     * The tie is broken the way the DAO breaks it: among the tasks updated at
     * the same moment, one of them comes first, and the same one comes first
     * every time. The real door breaks that tie by the greater `rowid` —
     * SQLite's own row number, which the table does not promise to be an
     * insertion chronology for good. The fake has no `rowid`, so it stands in
     * for the rule with the order of the map it keeps. That is an
     * approximation of the real tiebreaker, and deliberately so: a test that
     * passes here is a test about the behaviour, not about the numbers of
     * SQLite's rows.
     */
    override suspend fun searchTaskTitles(
        userId: String,
        query: TextMatchQuery,
        limit: Int,
    ): List<TaskEntity> =
        tasks.value.values
            .withIndex()
            .filter { (_, t) ->
                t.userId == userId && t.archivedAt == null &&
                    matchesTextMatch(query, t.title, t.description)
            }.sortedWith(
                compareByDescending<IndexedValue<TaskEntity>> { it.value.updatedAt }
                    .thenByDescending { it.index },
            ).take(limit)
            .map { it.value }

    /**
     * The tasks with the given ids — the rows the door reads after it has
     * decided which tasks it is offering.
     *
     * The order is not the order of the ids, exactly as the real query does
     * not promise one.
     */
    override suspend fun searchTasksByIds(
        userId: String,
        ids: List<String>,
    ): List<TaskEntity> =
        tasks.value.values
            .filter { t -> t.id in ids && t.userId == userId && t.archivedAt == null }

    override suspend fun searchNoteTitles(
        userId: String,
        query: TextMatchQuery,
        limit: Int,
    ): List<NoteMatchRow> =
        notes.value.values
            .filter { n ->
                n.userId == userId && n.archivedAt == null && n.deletedAt == null &&
                    matchesTextMatch(query, n.title)
            }.sortedByDescending { it.updatedAt }
            .take(limit)
            .map { entity -> NoteMatchRow(entity, offsets = null) }

    override fun watchTasksByMatch(
        userId: String,
        match: String,
    ): Flow<List<TaskMatchRow>> = noExpression("watchTasksByMatch")

    override fun watchNotesByMatch(
        userId: String,
        match: String,
        limit: Int,
    ): Flow<List<NoteMatchRow>> = noExpression("watchNotesByMatch")

    override fun watchProjectsByMatch(
        userId: String,
        match: String,
    ): Flow<List<ProjectMatchRow>> = noExpression("watchProjectsByMatch")

    override fun watchTagsByMatch(
        userId: String,
        match: String,
    ): Flow<List<TagMatchRow>> = noExpression("watchTagsByMatch")

    override suspend fun searchTaskTitleIdsByMatch(
        userId: String,
        match: String,
        limit: Int,
    ): List<String> = noExpression("searchTaskTitleIdsByMatch")

    override suspend fun searchNoteTitlesByMatch(
        userId: String,
        match: String,
        limit: Int,
    ): List<NoteMatchRow> = noExpression("searchNoteTitlesByMatch")

    /**
     * The raw surface is not implemented, and says so.
     *
     * A fake that answered a `MATCH` expression would have to parse the
     * expression — and the parser would be a second implementation of the rule,
     * agreeing with the first one only as long as nobody changed either. The
     * semantic surface answers the same questions with the one rule.
     */
    private fun noExpression(method: String): Nothing =
        error(
            "$method takes a MATCH expression, and the fake has no index to run it against. " +
                "Ask the fake a query — the methods that take a TextMatchQuery — so that there is " +
                "one implementation of the rule and not two.",
        )
}

/**
 * The one-shot reads of the task DAO — the reads a writer makes inside the
 * transaction that writes.
 *
 * They live here rather than in [FakeTaskDao] because that class is already at
 * the size limit `LargeClass` allows, and the three reads are a concern of their
 * own: a read that is observed on its own connection cannot see what the
 * transaction that writes has written.
 */
private abstract class FakeTaskOneShotReads(
    protected val store: MutableStateFlow<Map<String, TaskEntity>>,
    protected val crossRefs: MutableStateFlow<List<TaskTagCrossRef>>,
    protected val depRefs: MutableStateFlow<List<TaskDependencyCrossRef>>,
) : TaskDao {
    override suspend fun getTagIdsForUserOnce(
        taskId: String,
        userId: String,
    ): List<String> {
        if (store.value[taskId]?.userId != userId) return emptyList()
        return crossRefs.value.filter { it.taskId == taskId }.map { it.tagId }
    }

    override suspend fun getBlockingEdgeIdsForUserOnce(
        taskId: String,
        userId: String,
        verb: String,
    ): List<String> {
        if (store.value[taskId]?.userId != userId) return emptyList()
        return depRefs.value
            .filter { it.taskId == taskId && it.verb == verb }
            .map { it.dependsOnTaskId }
    }

    override suspend fun getTypedDependenciesForUserOnce(
        taskId: String,
        userId: String,
    ): List<TaskDependencyCrossRef> {
        if (store.value[taskId]?.userId != userId) return emptyList()
        return depRefs.value.filter { it.taskId == taskId }
    }
}

private class FakeTaskDao(
    store: MutableStateFlow<Map<String, TaskEntity>>,
    crossRefs: MutableStateFlow<List<TaskTagCrossRef>>,
    depRefs: MutableStateFlow<List<TaskDependencyCrossRef>>,
    private val tags: MutableStateFlow<Map<String, TagEntity>>,
    private val projectTagGroups: MutableStateFlow<List<ProjectInheritedTagGroupCrossRef>>,
    private val checklist: MutableStateFlow<Map<String, ChecklistItemEntity>>,
) : FakeTaskOneShotReads(store, crossRefs, depRefs) {
    override fun watchActive(userId: String): Flow<List<TaskEntity>> =
        store.map {
            it.values
                .filter { t -> t.userId == userId && t.archivedAt == null }
                .sortedWith(compareBy({ it.dueDate ?: "\uFFFF" }, { !it.isPinned }))
        }

    override fun watchNotDeferred(userId: String): Flow<List<TaskEntity>> =
        store.map {
            it.values
                .filter { t -> t.userId == userId && t.archivedAt == null && !t.someday }
                .sortedWith(compareBy({ it.dueDate ?: "\uFFFF" }, { !it.isPinned }))
        }

    override fun watchArchivableCountForUser(userId: String): Flow<Int> =
        store.map { map ->
            map.values.count { t -> t.userId == userId && t.completedAt != null && t.archivedAt == null }
        }

    override fun watchById(id: String): Flow<TaskEntity?> = store.map { it[id] }

    override fun watchByIdForUser(
        id: String,
        userId: String,
    ): Flow<TaskEntity?> = store.map { it[id]?.takeIf { t -> t.userId == userId } }

    override fun watchTrash(userId: String): Flow<List<TaskEntity>> =
        store.map {
            it.values
                .filter { t -> t.userId == userId && t.archivedAt != null }
                .sortedByDescending { it.archivedAt }
        }

    override suspend fun getTrashForUser(userId: String): List<TaskEntity> =
        store.value.values
            .filter { t -> t.userId == userId && t.archivedAt != null }
            .sortedByDescending { it.archivedAt }

    override fun watchSomeday(userId: String): Flow<List<TaskEntity>> =
        store.map {
            it.values
                .filter { t -> t.userId == userId && t.someday && t.archivedAt == null }
                .sortedByDescending { it.createdAt }
        }

    override fun watchByDate(
        userId: String,
        date: String,
    ): Flow<List<TaskEntity>> =
        store.map {
            it.values
                .filter { t -> t.userId == userId && t.archivedAt == null && t.dueDate == date }
                .sortedWith(compareBy({ !it.isPinned }, { it.dueTime ?: "" }))
        }

    override fun watchUpcoming(
        userId: String,
        today: String,
        endDate: String,
    ): Flow<List<TaskEntity>> =
        store.map {
            it.values
                .filter { t ->
                    val due = t.dueDate ?: return@filter false
                    t.userId == userId && t.archivedAt == null && due > today && due <= endDate
                }.sortedBy { it.dueDate }
        }

    override fun watchByProject(
        userId: String,
        projectId: String,
    ): Flow<List<TaskEntity>> =
        store.map {
            it.values
                .filter { t -> t.userId == userId && t.projectId == projectId && t.archivedAt == null }
                .sortedWith(compareBy({ !it.isPinned }, { it.dueDate ?: "" }))
        }

    override fun watchByDateRange(
        userId: String,
        from: String,
        to: String,
    ): Flow<List<TaskEntity>> =
        store.map {
            it.values
                .filter { t ->
                    val due = t.dueDate ?: return@filter false
                    t.userId == userId && t.archivedAt == null && due >= from && due <= to
                }.sortedBy { it.dueDate }
        }

    override fun observeSeriesForUser(
        seriesId: String,
        userId: String,
    ): Flow<List<TaskEntity>> =
        store.map {
            it.values.filter { t -> t.userId == userId && t.seriesId == seriesId }.sortedBy { it.dueDate }
        }

    override suspend fun getSeriesForUser(
        seriesId: String,
        userId: String,
    ): List<TaskEntity> =
        store.value.values
            .filter { t -> t.userId == userId && t.seriesId == seriesId }
            .sortedBy { it.dueDate }

    override suspend fun legacyRecurringForUser(userId: String): List<TaskEntity> =
        store.value.values
            .filter { t ->
                t.userId == userId && t.archivedAt == null && t.recurrenceRule != null && t.seriesId == null
            }.sortedBy { it.dueDate }

    override fun watchSubtasksForUser(
        parentId: String,
        userId: String,
    ): Flow<List<TaskEntity>> =
        store.map { map ->
            map.values
                .filter { it.parentTaskId == parentId && it.userId == userId && it.archivedAt == null }
                .sortedWith(compareBy<TaskEntity> { it.sortOrder }.thenBy { it.createdAt })
        }

    override suspend fun maxSubtaskSortOrderForUser(
        parentId: String,
        userId: String,
    ): Int? =
        store.value.values
            .filter { it.parentTaskId == parentId && it.userId == userId && it.archivedAt == null }
            .maxOfOrNull { it.sortOrder }

    override suspend fun listSubtaskIdsForUser(
        parentId: String,
        userId: String,
    ): List<String> =
        store.value.values
            .filter { it.parentTaskId == parentId && it.userId == userId && it.archivedAt == null }
            .sortedWith(compareBy<TaskEntity> { it.sortOrder }.thenBy { it.createdAt })
            .map { it.id }

    override suspend fun reorderSubtasksForUser(
        parentId: String,
        orderedIds: List<String>,
        updatedAt: Long,
        userId: String,
    ) {
        val currentIds = listSubtaskIdsForUser(parentId, userId).toSet()
        require(orderedIds.size == currentIds.size && orderedIds.toSet() == currentIds) {
            "Reorder must include the full current subtask set for parent $parentId"
        }
        store.update { current ->
            val updated = current.toMutableMap()
            orderedIds.forEachIndexed { index, id ->
                val existing = updated[id] ?: return@forEachIndexed
                if (existing.parentTaskId != parentId || existing.userId != userId) return@forEachIndexed
                updated[id] = existing.copy(sortOrder = index, updatedAt = updatedAt)
            }
            updated
        }
    }

    override suspend fun updateSubtaskSortOrderForUser(
        taskId: String,
        parentId: String,
        sortOrder: Int,
        updatedAt: Long,
        userId: String,
    ): Int {
        var updated = 0
        store.update { current ->
            val existing = current[taskId]
            if (existing == null || existing.parentTaskId != parentId || existing.userId != userId) {
                return@update current
            }
            updated = 1
            current + (taskId to existing.copy(sortOrder = sortOrder, updatedAt = updatedAt))
        }
        return updated
    }

    override fun watchByTag(
        userId: String,
        tagId: String,
    ): Flow<List<TaskEntity>> =
        kotlinx.coroutines.flow.combine(store, crossRefs, tags, projectTagGroups) { tasks, refs, tagsMap, ptgRefs ->
            val directlyTagged = refs.filter { it.tagId == tagId }.map { it.taskId }.toSet()
            val inheritedViaProject =
                ptgRefs
                    .filter { ptg -> tagsMap.values.any { t -> t.groupId == ptg.tagGroupId && t.id == tagId } }
                    .mapNotNull { ptg -> tasks.values.find { t -> t.projectId == ptg.projectId }?.id }
                    .toSet()
            val allIds = directlyTagged + inheritedViaProject
            tasks.values
                .filter { t ->
                    t.userId == userId && t.archivedAt == null && t.id in allIds
                }.sortedWith(compareBy({ it.dueDate ?: "\uFFFF" }, { !it.isPinned }))
        }

    override fun watchByAnyTag(
        userId: String,
        tagIds: List<String>,
    ): Flow<List<TaskEntity>> =
        kotlinx.coroutines.flow.combine(store, crossRefs, tags, projectTagGroups) { tasks, refs, tagsMap, ptgRefs ->
            val directlyTagged = refs.filter { it.tagId in tagIds }.map { it.taskId }.toSet()
            val inheritedViaProject =
                ptgRefs
                    .filter { ptg -> tagsMap.values.any { t -> t.groupId == ptg.tagGroupId && t.id in tagIds } }
                    .mapNotNull { ptg -> tasks.values.find { t -> t.projectId == ptg.projectId }?.id }
                    .toSet()
            val allIds = directlyTagged + inheritedViaProject
            tasks.values
                .filter { t ->
                    t.userId == userId && t.archivedAt == null && t.id in allIds
                }.sortedWith(compareBy({ it.dueDate ?: "\uFFFF" }, { !it.isPinned }))
        }

    override fun watchByAllTags(
        userId: String,
        tagIds: List<String>,
        size: Int,
    ): Flow<List<TaskEntity>> =
        kotlinx.coroutines.flow.combine(store, crossRefs, tags, projectTagGroups) { tasks, refs, tagsMap, ptgRefs ->
            // Build per-task set of tags: direct + inherited via the task's project
            val taskTagSets = mutableMapOf<String, MutableSet<String>>()
            for (t in tasks.values) {
                if (t.archivedAt != null || t.userId != userId) continue
                val direct = refs.filter { it.taskId == t.id && it.tagId in tagIds }.map { it.tagId }.toMutableSet()
                val inherited = mutableSetOf<String>()
                t.projectId?.let { pid ->
                    val inheritedGroupIds = ptgRefs.filter { it.projectId == pid }.map { it.tagGroupId }.toSet()
                    tagsMap.values
                        .filter { it.groupId in inheritedGroupIds && it.id in tagIds }
                        .forEach { inherited.add(it.id) }
                }
                taskTagSets[t.id] = (direct + inherited).toMutableSet()
            }
            val matchingIds =
                taskTagSets.entries
                    .filter { it.value.size == tagIds.toSet().size && tagIds.all { id -> id in it.value } }
                    .map { it.key }
                    .toSet()
            tasks.values
                .filter { t ->
                    t.userId == userId && t.archivedAt == null && t.id in matchingIds
                }.sortedWith(compareBy({ it.dueDate ?: "\uFFFF" }, { !it.isPinned }))
        }

    override fun watchByPriorities(
        userId: String,
        priorities: List<String>,
    ): Flow<List<TaskEntity>> =
        store.map { tasks ->
            tasks.values
                .filter { t ->
                    t.userId == userId && t.archivedAt == null && t.priority.name in priorities
                }.sortedWith(compareBy({ it.dueDate ?: "\uFFFF" }, { !it.isPinned }))
        }

    override fun watchByRegexp(
        userId: String,
        pattern: String,
    ): Flow<List<TaskEntity>> =
        store.map { tasks ->
            tasks.values
                .filter { t ->
                    t.userId == userId && t.archivedAt == null &&
                        t.title.contains(pattern, ignoreCase = true)
                }.sortedWith(compareBy({ it.dueDate ?: "\uFFFF" }, { !it.isPinned }))
        }

    override fun watchPinned(userId: String): Flow<List<TaskEntity>> =
        store.map {
            it.values
                .filter { t -> t.userId == userId && t.isPinned && t.archivedAt == null }
                .sortedWith(compareBy({ !it.isPinned }, { it.dueDate ?: "" }))
        }

    override suspend fun upsert(task: TaskEntity) {
        store.update { it + (task.id to task) }
    }

    /**
     * Applies [fn] to the task only when it exists **and** belongs to [userId],
     * returning the affected row count — mirroring the `WHERE id AND user_id`
     * contract of the real DAO. Returning 0 here is what makes tests able to
     * assert cross-user isolation instead of passing vacuously.
     */
    private fun mutateTaskForUser(
        id: String,
        userId: String,
        fn: (TaskEntity) -> TaskEntity,
    ): Int {
        var affected = 0
        store.update { current ->
            val existing = current[id]
            if (existing == null || existing.userId != userId) {
                current
            } else {
                affected = 1
                current + (id to fn(existing))
            }
        }
        return affected
    }

    private fun ownsTask(
        id: String,
        userId: String,
    ): Boolean = store.value[id]?.userId == userId

    override suspend fun softDeleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int = mutateTaskForUser(id, userId) { it.copy(archivedAt = ts, updatedAt = ts) }

    override suspend fun restoreForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int = mutateTaskForUser(id, userId) { it.copy(archivedAt = null, updatedAt = ts) }

    override suspend fun getById(id: String): TaskEntity? = store.value[id]

    override suspend fun getByIdForUser(
        id: String,
        userId: String,
    ): TaskEntity? = store.value[id]?.takeIf { it.userId == userId }

    override suspend fun markCompleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int = mutateTaskForUser(id, userId) { it.copy(completedAt = ts, updatedAt = ts) }

    override suspend fun markIncompleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int = mutateTaskForUser(id, userId) { it.copy(completedAt = null, updatedAt = ts) }

    override suspend fun markCompleteIfNotBlockedForUser(
        id: String,
        ts: Long,
        userId: String,
        verb: String,
    ): Int {
        val task = store.value[id]?.takeIf { it.userId == userId } ?: return 0
        val blockerOpen =
            depRefs.value.any { ref ->
                ref.taskId == id &&
                    ref.verb == verb &&
                    store.value[ref.dependsOnTaskId]?.let { it.completedAt == null && it.archivedAt == null } == true
            }
        if (blockerOpen) return 0
        return mutateTaskForUser(id, userId) { it.copy(completedAt = ts, updatedAt = ts) }
    }

    override suspend fun setDueDateForUser(
        id: String,
        dueDate: String?,
        updatedAt: Long,
        userId: String,
    ): Int = mutateTaskForUser(id, userId) { it.copy(dueDate = dueDate, updatedAt = updatedAt) }

    override suspend fun blockedTaskIdsForUser(
        taskIds: List<String>,
        userId: String,
        verb: String,
    ): List<String> =
        depRefs.value
            .filter { ref ->
                ref.taskId in taskIds &&
                    ref.verb == verb &&
                    store.value[ref.dependsOnTaskId]?.let { it.completedAt == null && it.archivedAt == null } == true
            }.map { it.taskId }
            .distinct()

    override suspend fun setPinnedForUser(
        id: String,
        pinned: Boolean,
        ts: Long,
        userId: String,
    ): Int = mutateTaskForUser(id, userId) { it.copy(isPinned = pinned, updatedAt = ts) }

    override suspend fun archiveCompletedForUser(
        ts: Long,
        userId: String,
    ): Int {
        var count = 0
        store.update { current ->
            current.mapValues { (_, task) ->
                if (task.userId == userId && task.completedAt != null && task.archivedAt == null) {
                    count++
                    task.copy(archivedAt = ts, updatedAt = ts)
                } else {
                    task
                }
            }
        }
        return count
    }

    override suspend fun upsertTagCrossRef(ref: TaskTagCrossRef) {
        crossRefs.update { it + ref }
    }

    override suspend fun upsertTagCrossRefForUser(
        taskId: String,
        tagId: String,
        userId: String,
    ) {
        if (!ownsTask(taskId, userId)) return
        crossRefs.update { it + TaskTagCrossRef(taskId = taskId, tagId = tagId) }
    }

    override suspend fun removeTagRefForUser(
        taskId: String,
        tagId: String,
        userId: String,
    ): Int {
        if (!ownsTask(taskId, userId)) return 0
        crossRefs.update { it.filterNot { r -> r.taskId == taskId && r.tagId == tagId } }
        return 1
    }

    override fun getTagIdsForTask(taskId: String): Flow<List<String>> =
        crossRefs.map { refs -> refs.filter { it.taskId == taskId }.map { it.tagId } }

    override fun getTagIdsForUser(
        taskId: String,
        userId: String,
    ): Flow<List<String>> =
        combine(crossRefs, store) { refs, tasks ->
            if (tasks[taskId]?.userId != userId) {
                emptyList()
            } else {
                refs.filter { it.taskId == taskId }.map { it.tagId }
            }
        }

    override fun getOrderingEdgeIdsForUser(
        taskId: String,
        userId: String,
    ): Flow<List<String>> =
        combine(depRefs, store) { refs, tasks ->
            if (tasks[taskId]?.userId != userId) {
                emptyList()
            } else {
                refs.filter { it.taskId == taskId }.map { it.dependsOnTaskId }
            }
        }

    override fun getBlockingEdgeIdsForUser(
        taskId: String,
        userId: String,
        verb: String,
    ): Flow<List<String>> =
        combine(depRefs, store) { refs, tasks ->
            if (tasks[taskId]?.userId != userId) {
                emptyList()
            } else {
                refs.filter { it.taskId == taskId && it.verb == verb }.map { it.dependsOnTaskId }
            }
        }

    override suspend fun upsertDependency(ref: TaskDependencyCrossRef) {
        depRefs.update { existing ->
            if (existing.any { it.taskId == ref.taskId && it.dependsOnTaskId == ref.dependsOnTaskId }) {
                existing
            } else {
                existing + ref
            }
        }
    }

    override suspend fun upsertDependencyForUser(
        taskId: String,
        depId: String,
        verb: String,
        userId: String,
    ) {
        if (!ownsTask(taskId, userId)) return
        upsertDependency(TaskDependencyCrossRef(taskId = taskId, dependsOnTaskId = depId, verb = verb))
    }

    override suspend fun removeDependencyForUser(
        taskId: String,
        depId: String,
        userId: String,
    ): Int {
        if (!ownsTask(taskId, userId)) return 0
        depRefs.update { it.filterNot { r -> r.taskId == taskId && r.dependsOnTaskId == depId } }
        return 1
    }

    override suspend fun removeDependencyForVerb(
        taskId: String,
        depId: String,
        verb: String,
        userId: String,
    ): Int {
        if (!ownsTask(taskId, userId)) return 0
        val before = depRefs.value.count { r -> r.taskId == taskId && r.dependsOnTaskId == depId && r.verb == verb }
        depRefs.update { it.filterNot { r -> r.taskId == taskId && r.dependsOnTaskId == depId && r.verb == verb } }
        return before
    }

    override fun observeTypedDependenciesForUser(
        taskId: String,
        userId: String,
    ): Flow<List<TaskDependencyCrossRef>> = depRefs.map { refs -> refs.filter { it.taskId == taskId } }

    override suspend fun clearDependenciesForUser(
        taskId: String,
        userId: String,
    ): Int {
        if (!ownsTask(taskId, userId)) return 0
        val before = depRefs.value.count { it.taskId == taskId }
        depRefs.update { it.filterNot { r -> r.taskId == taskId } }
        return before
    }

    override suspend fun listAllForUser(userId: String): List<TaskEntity> =
        store.value.values.filter { it.userId == userId }

    override suspend fun listAllDependenciesForUser(userId: String): List<TaskDependencyCrossRef> =
        depRefs.value.filter { ref ->
            store.value[ref.taskId]?.userId == userId
        }

    override suspend fun listAllTagsForUser(userId: String): List<TaskTagCrossRef> =
        crossRefs.value.filter { ref ->
            store.value[ref.taskId]?.userId == userId
        }

    override fun observeTagCrossRefs(userId: String): Flow<List<TaskTagCrossRef>> = crossRefs

    // The selector-scoped cross-reference reads live in [FakeSelectorCrossRefs], which
    // this class delegates to: adding them here pushed this dao past detekt's size
    // limit, and they are a coherent group — the reads that name a selector instead of
    // listing ids.
    private val selectorCrossRefs =
        FakeSelectorCrossRefs(store = store, crossRefs = crossRefs, depRefs = depRefs)

    override fun observeTagCrossRefsOfSubtasks(
        parentId: String,
        userId: String,
    ) = selectorCrossRefs.tagRefsOfSubtasks(parentId, userId)

    override fun observeDependencyCrossRefsOfSubtasks(
        parentId: String,
        userId: String,
    ) = selectorCrossRefs.dependencyRefsOfSubtasks(parentId, userId)

    override fun observeTagCrossRefsOfSeries(
        seriesId: String,
        userId: String,
    ) = selectorCrossRefs.tagRefsOfSeries(seriesId, userId)

    override fun observeDependencyCrossRefsOfSeries(
        seriesId: String,
        userId: String,
    ) = selectorCrossRefs.dependencyRefsOfSeries(seriesId, userId)

    override suspend fun blockingTasksForUser(
        taskId: String,
        userId: String,
        verb: String,
    ): List<TaskEntity> {
        // Both rows are scoped, as the SQL scopes them: the task that holds the edge
        // and the prerequisite it points at. Checking only the prerequisite would let
        // the fake answer for a task another profile owns.
        if (store.value[taskId]?.userId != userId) return emptyList()
        return depRefs.value
            .filter { ref ->
                ref.taskId == taskId &&
                    ref.verb == verb &&
                    store.value[ref.dependsOnTaskId]?.let {
                        it.userId == userId && it.completedAt == null && it.archivedAt == null
                    } == true
            }.mapNotNull { store.value[it.dependsOnTaskId] }
    }

    override fun observeDependencyCrossRefs(userId: String): Flow<List<TaskDependencyCrossRef>> = depRefs

    override suspend fun setOutgoingLinksForUser(
        id: String,
        linksJson: String,
        updatedAt: Long,
        userId: String,
    ): Int = mutateTaskForUser(id, userId) { it.copy(outgoingLinks = linksJson, updatedAt = updatedAt) }

    override suspend fun getBacklinkTasks(
        url: String,
        userId: String,
    ): List<TaskEntity> =
        store.value.values
            .filter { t ->
                t.userId == userId && t.archivedAt == null && storedLinks(t.outgoingLinks).contains(url)
            }.take(20)

    // ── Profile-scoped wipe ───────────────────────────────────────────────────
    //
    // The real statements reach every row the profile owns, archived ones
    // included. A fake that swept only the live rows would hide the defect the
    // wipe exists to fix.

    override suspend fun deleteAllForUser(userId: String): Int {
        val doomed = store.value.values.filter { it.userId == userId }
        store.update { map -> map.filterValues { it.userId != userId } }
        return doomed.size
    }

    /**
     * The single-row counterpart of [deleteAllForUser]: one task of one profile,
     * and nothing else.
     */
    override suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int {
        val existing = store.value[id] ?: return 0
        if (existing.userId != userId) return 0
        store.update { it - id }
        return 1
    }

    /**
     * The children of a task that is gone lose their link to it: the real table
     * carries no foreign key and no cascade, so the link would point at nothing.
     */
    override suspend fun clearParentLinksForUser(
        parentId: String,
        userId: String,
    ): Int {
        val children = store.value.values.filter { it.userId == userId && it.parentTaskId == parentId }
        val childIds = children.map { it.id }.toSet()
        store.update { map ->
            map.mapValues { (id, row) ->
                if (id in childIds) row.copy(parentTaskId = null) else row
            }
        }
        return children.size
    }

    override suspend fun deleteTagRefsForUser(userId: String): Int {
        val owned =
            store.value.values
                .filter { it.userId == userId }
                .map { it.id }
                .toSet()
        val doomed = crossRefs.value.count { it.taskId in owned }
        crossRefs.update { refs -> refs.filterNot { it.taskId in owned } }
        return doomed
    }

    override suspend fun deleteDependenciesForUser(userId: String): Int {
        val owned =
            store.value.values
                .filter { it.userId == userId }
                .map { it.id }
                .toSet()
        val doomed = depRefs.value.count { it.taskId in owned || it.dependsOnTaskId in owned }
        depRefs.update { refs -> refs.filterNot { it.taskId in owned || it.dependsOnTaskId in owned } }
        return doomed
    }

    override suspend fun deleteChecklistItemsForUser(userId: String): Int {
        val owned =
            store.value.values
                .filter { it.userId == userId }
                .map { it.id }
                .toSet()
        val doomed = checklist.value.values.count { it.taskId in owned }
        checklist.update { items -> items.filterValues { it.taskId !in owned } }
        return doomed
    }
}

// ─── NoteDao ──────────────────────────────────────────────────────────────────

private class FakeNoteDao(
    private val store: MutableStateFlow<Map<String, NoteEntity>>,
    private val tasks: MutableStateFlow<Map<String, TaskEntity>>,
) : NoteDao {
    override fun watchAll(userId: String): Flow<List<NoteEntity>> =
        store.map {
            it.values
                .filter { n -> n.userId == userId && n.archivedAt == null && n.deletedAt == null }
                .sortedWith(compareBy({ !it.isPinned }, { it.sortOrder }, { -it.updatedAt }))
        }

    override fun watchPinned(userId: String): Flow<List<NoteEntity>> =
        store.map {
            it.values
                .filter { n -> n.userId == userId && n.isPinned && n.archivedAt == null && n.deletedAt == null }
                .sortedByDescending { it.pinnedAt }
        }

    override fun watchArchived(userId: String): Flow<List<NoteEntity>> =
        store.map {
            it.values
                .filter { n -> n.userId == userId && n.archivedAt != null && n.deletedAt == null }
                .sortedByDescending { it.archivedAt }
        }

    override fun watchRootNotes(userId: String): Flow<List<NoteEntity>> =
        store.map {
            it.values
                .filter { n ->
                    n.userId == userId && n.parentNoteId == null && !n.isFolder &&
                        n.archivedAt == null && n.deletedAt == null
                }.sortedWith(compareBy({ it.sortOrder }, { -it.updatedAt }))
        }

    override fun watchByIdForUser(
        id: String,
        userId: String,
    ): Flow<NoteEntity?> =
        store.map { n ->
            n.values.find { it.id == id && it.userId == userId }
        }

    override suspend fun getByIdForUser(
        id: String,
        userId: String,
    ): NoteEntity? = store.value.values.find { it.id == id && it.userId == userId }

    override fun watchChildrenForUser(
        parentId: String,
        userId: String,
    ): Flow<List<NoteEntity>> =
        store.map { items ->
            items.values
                .filter { n ->
                    n.parentNoteId == parentId &&
                        n.userId == userId &&
                        n.archivedAt == null &&
                        n.deletedAt == null
                }.sortedWith(compareBy({ it.sortOrder }, { it.title }))
        }

    override fun watchByTaskForUser(
        taskId: String,
        userId: String,
    ): Flow<List<NoteEntity>> =
        store.map { map ->
            map.values
                .filter { n ->
                    n.taskId == taskId && n.userId == userId && n.deletedAt == null
                }.sortedByDescending { n -> n.createdAt }
                .take(50)
        }

    override fun watchByProjectForUser(
        projectId: String,
        userId: String,
        limit: Int,
    ): Flow<List<NoteEntity>> =
        store.map { map ->
            map.values
                .filter { n ->
                    n.userId == userId && n.deletedAt == null && n.hangsOnTaskOf(projectId)
                }.sortedWith(compareByDescending<NoteEntity> { it.createdAt }.thenBy { it.id })
                .take(limit)
        }

    override suspend fun countByProjectForUser(
        projectId: String,
        userId: String,
    ): Int =
        store.value.values.count { n ->
            n.userId == userId && n.deletedAt == null && n.hangsOnTaskOf(projectId)
        }

    override suspend fun updateContentIfVersion(
        id: String,
        title: String,
        markdown: String?,
        html: String?,
        wordCount: Int,
        charCount: Int,
        updatedAt: Long,
        expectedUpdatedAt: Long,
        userId: String,
    ): Int {
        val existing = store.value[id]?.takeIf { it.userId == userId } ?: return 0
        if (existing.updatedAt != expectedUpdatedAt) return 0
        store.update {
            it + (
                id to
                    existing.copy(
                        title = title,
                        bodyMarkdown = markdown,
                        bodyHtml = html,
                        wordCount = wordCount,
                        charCount = charCount,
                        updatedAt = updatedAt,
                    )
            )
        }
        return 1
    }

    override fun watchPlainAttachedToTaskForUser(
        taskId: String,
        userId: String,
        limit: Int,
    ): Flow<List<NoteEntity>> =
        store.map { map ->
            map.values
                .filter { n ->
                    n.taskId == taskId && n.userId == userId && n.deletedAt == null &&
                        n.archivedAt == null &&
                        n.kind == com.singularity.todo.feature.notes.NoteKind.Plain && !n.isFolder
                }.sortedWith(compareByDescending<NoteEntity> { it.createdAt }.thenBy { it.id })
                .take(limit)
        }

    /**
     * The notes attached directly to a project — `notes.project_id`, not the join
     * through the project's tasks that [watchByProjectForUser] runs.
     */
    override fun watchAttachedToProjectForUser(
        projectId: String,
        userId: String,
        limit: Int,
    ): Flow<List<NoteEntity>> =
        store.map { map ->
            map.values
                .filter { n ->
                    n.userId == userId && n.deletedAt == null && n.archivedAt == null &&
                        n.projectId == projectId &&
                        n.kind == com.singularity.todo.feature.notes.NoteKind.Plain && !n.isFolder
                }.sortedWith(compareByDescending<NoteEntity> { it.createdAt }.thenBy { it.id })
                .take(limit)
        }

    /**
     * The Knowledge articles attached directly to a project.
     *
     * The fake's stand-in for the statement the real query runs: the same filters,
     * the same order and the same marker — the classification happens before the
     * page is cut, exactly as it does in SQL. The owner is exactly one too: a note
     * attached to a project *and* to a task is in neither library.
     */
    override fun watchKnowledgeArticlesForProjectForUser(
        projectId: String,
        userId: String,
        limit: Int,
    ): Flow<List<NoteEntity>> =
        store.map { map ->
            map.values
                .filter { n ->
                    n.userId == userId && n.deletedAt == null && n.archivedAt == null &&
                        n.projectId == projectId && n.taskId == null &&
                        n.kind == com.singularity.todo.feature.notes.NoteKind.Plain && !n.isFolder &&
                        KnowledgeArticle.carriesSources(n.bodyHtml, n.bodyMarkdown)
                }.sortedWith(compareByDescending<NoteEntity> { it.createdAt }.thenBy { it.id })
                .take(limit)
        }

    /** The Knowledge articles attached directly to a task — one owner, as above. */
    override fun watchKnowledgeArticlesForTaskForUser(
        taskId: String,
        userId: String,
        limit: Int,
    ): Flow<List<NoteEntity>> =
        store.map { map ->
            map.values
                .filter { n ->
                    n.taskId == taskId && n.userId == userId && n.deletedAt == null &&
                        n.archivedAt == null && n.projectId == null &&
                        n.kind == com.singularity.todo.feature.notes.NoteKind.Plain && !n.isFolder &&
                        KnowledgeArticle.carriesSources(n.bodyHtml, n.bodyMarkdown)
                }.sortedWith(compareByDescending<NoteEntity> { it.createdAt }.thenBy { it.id })
                .take(limit)
        }

    /**
     * Whether the note hangs on a task of [projectId] — the fake's stand-in for the
     * join the real query runs over `notes.task_id → tasks.project_id`.
     */
    private fun NoteEntity.hangsOnTaskOf(projectId: String): Boolean {
        val taskId = taskId ?: return false
        val task = tasks.value[taskId] ?: return false
        return task.projectId == projectId && task.archivedAt == null
    }

    override suspend fun upsert(note: NoteEntity) {
        store.update { it + (note.id to note) }
    }

    /**
     * Applies [fn] only when the note exists **and** belongs to [userId],
     * returning the affected row count — mirroring the real DAO's
     * `WHERE id AND user_id` contract.
     */
    private fun mutateForUser(
        id: String,
        userId: String,
        fn: (NoteEntity) -> NoteEntity,
    ): Int {
        var affected = 0
        store.update { current ->
            val existing = current[id]
            if (existing == null || existing.userId != userId) {
                current
            } else {
                affected = 1
                current + (id to fn(existing))
            }
        }
        return affected
    }

    override suspend fun softDeleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int = mutateForUser(id, userId) { it.copy(deletedAt = ts, updatedAt = ts) }

    override suspend fun restoreForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int = mutateForUser(id, userId) { it.copy(deletedAt = null, updatedAt = ts) }

    override suspend fun archiveForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int = mutateForUser(id, userId) { it.copy(archivedAt = ts, updatedAt = ts) }

    override suspend fun unarchiveForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int = mutateForUser(id, userId) { it.copy(archivedAt = null, updatedAt = ts) }

    override suspend fun updateContentForUser(
        id: String,
        title: String,
        markdown: String,
        html: String,
        wordCount: Int,
        charCount: Int,
        updatedAt: Long,
        userId: String,
    ): Int =
        mutateForUser(id, userId) {
            it.copy(
                title = title,
                bodyMarkdown = markdown,
                bodyHtml = html,
                wordCount = wordCount,
                charCount = charCount,
                updatedAt = updatedAt,
            )
        }

    override suspend fun setPinnedForUser(
        id: String,
        pinned: Boolean,
        pinnedAt: Long?,
        ts: Long,
        userId: String,
    ): Int = mutateForUser(id, userId) { it.copy(isPinned = pinned, pinnedAt = pinnedAt, updatedAt = ts) }

    override suspend fun setColorForUser(
        id: String,
        color: Int?,
        ts: Long,
        userId: String,
    ): Int = mutateForUser(id, userId) { it.copy(color = color, updatedAt = ts) }

    override suspend fun setSortOrderForUser(
        id: String,
        sortOrder: Int,
        ts: Long,
        userId: String,
    ): Int = mutateForUser(id, userId) { it.copy(sortOrder = sortOrder, updatedAt = ts) }

    override suspend fun listAllForUser(userId: String): List<NoteEntity> =
        store.value.values.filter { it.userId == userId }

    override suspend fun setOutgoingLinksForUser(
        id: String,
        linksJson: String,
        updatedAt: Long,
        userId: String,
    ): Int = mutateForUser(id, userId) { it.copy(outgoingLinks = linksJson, updatedAt = updatedAt) }

    override suspend fun getBacklinkNotes(
        url: String,
        userId: String,
    ): List<NoteEntity> =
        store.value.values
            .filter { n ->
                n.userId == userId && n.deletedAt == null && storedLinks(n.outgoingLinks).contains(url)
            }.take(20)

    override suspend fun getNotesLinkingToTask(
        url: String,
        userId: String,
    ): List<NoteEntity> =
        store.value.values
            .filter { n ->
                n.userId == userId && n.deletedAt == null && storedLinks(n.outgoingLinks).contains(url)
            }.take(20)

    // ── Templates and daily notes ─────────────────────────────────────────────

    override fun watchTemplates(userId: String): Flow<List<NoteEntity>> =
        store.map { map ->
            map.values
                .filter { n ->
                    n.userId == userId && n.kind.name == "Template" && n.deletedAt == null
                }.sortedBy { it.title }
        }

    override suspend fun getDailyNote(
        userId: String,
        dateKey: String,
    ): NoteEntity? =
        store.value.values.find {
            it.userId == userId && it.kind.name == "Daily" && it.title == dateKey && it.deletedAt == null
        }

    override suspend fun getDailyNoteForProject(
        userId: String,
        dateKey: String,
        projectId: String?,
    ): NoteEntity? =
        store.value.values.find {
            it.userId == userId && it.kind.name == "Daily" && it.title == dateKey && it.projectId == projectId &&
                it.deletedAt == null
        }

    override fun watchDailyNotesInRange(
        userId: String,
        from: String,
        to: String,
    ): Flow<List<NoteEntity>> =
        store.map { map ->
            map.values
                .filter { n ->
                    n.userId == userId && n.kind.name == "Daily" && n.deletedAt == null && n.title >= from &&
                        n.title <= to
                }.sortedBy { it.title }
        }

    override suspend fun setKindForUser(
        id: String,
        kind: String,
        ts: Long,
        userId: String,
    ): Int =
        mutateForUser(id, userId) {
            it.copy(
                kind =
                    com.singularity.todo.feature.notes.NoteKind
                        .valueOf(kind),
                updatedAt = ts,
            )
        }

    /**
     * The real statement reaches every row the profile owns, deleted and
     * archived ones included — a fake that swept only the live rows would hide
     * the defect the wipe exists to fix.
     */
    override suspend fun deleteAllForUser(userId: String): Int {
        val doomed = store.value.values.filter { it.userId == userId }
        store.update { map -> map.filterValues { it.userId != userId } }
        return doomed.size
    }

    /**
     * The single-row counterpart of [deleteAllForUser]: one note of one profile,
     * and nothing else.
     */
    override suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int {
        val existing = store.value[id] ?: return 0
        if (existing.userId != userId) return 0
        store.update { it - id }
        return 1
    }
}

// ─── ProjectDao ────────────────────────────────────────────────────────────────

private class FakeProjectDao(private val store: MutableStateFlow<Map<String, ProjectEntity>>) : ProjectDao {
    override fun watchAll(userId: String): Flow<List<ProjectEntity>> =
        store.map {
            it.values
                .filter { p -> p.userId == userId && !p.isDeleted && p.closedAt == null }
                .sortedWith(compareBy({ it.sortOrder }, { it.name }))
        }

    override fun watchClosedForUser(userId: String): Flow<List<ProjectEntity>> =
        store.map {
            it.values
                .filter { p -> p.userId == userId && !p.isDeleted && p.closedAt != null }
                .sortedWith(compareByDescending<ProjectEntity> { it.closedAt }.thenBy { it.name })
        }

    override fun watchAllIncludingClosed(userId: String): Flow<List<ProjectEntity>> =
        store.map {
            it.values
                .filter { p -> p.userId == userId && !p.isDeleted }
                .sortedWith(compareBy({ it.sortOrder }, { it.name }))
        }

    // ─── UserId-scoped reads (Phase 2.8 fix) ──────────────────────────────────
    override fun watchByIdForUser(
        id: String,
        userId: String,
    ): Flow<ProjectEntity?> =
        store.map {
            it[id]?.takeIf { p ->
                p.userId ==
                    userId
            }
        }

    override suspend fun getByIdForUser(
        id: String,
        userId: String,
    ): ProjectEntity? =
        store.value[id]?.takeIf {
            it.userId ==
                userId
        }

    override fun watchByParentForUser(
        parentId: String,
        userId: String,
    ): Flow<List<ProjectEntity>> =
        store.map {
            it.values.filter { p ->
                p.parentId == parentId && p.userId == userId && !p.isDeleted && p.closedAt == null
            }
        }

    override fun watchAllWithCounts(
        userId: String,
    ): Flow<List<com.singularity.todo.core.database.ProjectWithCountRow>> =
        store.map { map ->
            map.values
                .filter { it.userId == userId && !it.isDeleted && it.closedAt == null }
                .sortedWith(compareBy({ it.sortOrder }, { it.name }))
                .map { entity ->
                    com.singularity.todo.core.database.ProjectWithCountRow(
                        project = entity,
                        totalCount = 0,
                        completedCount = 0,
                    )
                }
        }

    override suspend fun closeForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int = mutateForUser(id, userId) { it.copy(closedAt = ts, updatedAt = ts) }

    override suspend fun reopenForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int = mutateForUser(id, userId) { if (it.closedAt == null) it else it.copy(closedAt = null, updatedAt = ts) }

    override suspend fun updateNameAndDescriptionForUser(
        id: String,
        name: String,
        description: String?,
        ts: Long,
        userId: String,
    ): Int = mutateForUser(id, userId) { it.copy(name = name, description = description, updatedAt = ts) }

    override suspend fun setParentForUser(
        id: String,
        parentId: String?,
        ts: Long,
        userId: String,
    ): Int = mutateForUser(id, userId) { it.copy(parentId = parentId, updatedAt = ts) }

    override suspend fun setSortOrderForUser(
        id: String,
        sortOrder: Int,
        ts: Long,
        userId: String,
    ): Int = mutateForUser(id, userId) { it.copy(sortOrder = sortOrder, updatedAt = ts) }

    override suspend fun restoreForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int = mutateForUser(id, userId) { it.copy(isDeleted = false, deletedAt = null, updatedAt = ts) }

    override suspend fun findByIdempotencyKeyForUser(
        key: String,
        userId: String,
    ): ProjectEntity? = store.value.values.firstOrNull { it.idempotencyKey == key && it.userId == userId }

    override suspend fun touchUpdatedAtForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int = mutateForUser(id, userId) { it.copy(updatedAt = ts) }

    override suspend fun findByNameForUser(
        userId: String,
        name: String,
    ): ProjectEntity? =
        store.value.values.firstOrNull {
            it.userId == userId && !it.isDeleted && it.closedAt == null &&
                it.name.equals(
                    name,
                    ignoreCase = true,
                )
        }

    override suspend fun upsert(project: ProjectEntity) {
        store.update { it + (project.id to project) }
    }

    override suspend fun softDeleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int = mutateForUser(id, userId) { it.copy(isDeleted = true, deletedAt = ts, updatedAt = ts) }

    override suspend fun listAllForUser(userId: String): List<ProjectEntity> =
        store.value.values.filter { it.userId == userId }

    /**
     * The real statement reaches every row the profile owns, deleted ones
     * included — a fake that swept only the live rows would hide the defect the
     * wipe exists to fix.
     */
    override suspend fun deleteAllForUser(userId: String): Int {
        val doomed = store.value.values.filter { it.userId == userId }
        store.update { map -> map.filterValues { it.userId != userId } }
        return doomed.size
    }

    /**
     * The single-row counterpart of [deleteAllForUser]: one project of one
     * profile, and nothing else.
     */
    override suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int {
        val existing = store.value[id] ?: return 0
        if (existing.userId != userId) return 0
        store.update { it - id }
        return 1
    }

    private fun mutateForUser(
        id: String,
        userId: String,
        fn: (ProjectEntity) -> ProjectEntity,
    ): Int {
        store.update { current ->
            val existing = current[id] ?: return@update current
            if (existing.userId != userId) return@update current
            current + (id to fn(existing))
        }
        return 1
    }

    private fun mutate(
        id: String,
        fn: (ProjectEntity) -> ProjectEntity,
    ) {
        store.update { current ->
            val existing = current[id] ?: return@update current
            current + (id to fn(existing))
        }
    }
}

// ─── TagDao ────────────────────────────────────────────────────────────────────

private class FakeTagDao(private val store: MutableStateFlow<Map<String, TagEntity>>) : TagDao {
    override fun watchAll(userId: String): Flow<List<TagEntity>> =
        store.map {
            it.values
                .filter { t -> t.userId == userId && t.deletedAt == null }
                .sortedWith(compareBy({ it.sortOrder }, { it.name }))
        }

    override fun watchById(id: String): Flow<TagEntity?> = store.map { it[id] }

    override fun watchByIdForUser(
        id: String,
        userId: String,
    ): Flow<TagEntity?> =
        store.map {
            it[id]?.takeIf { t -> t.userId == userId && t.deletedAt == null }
        }

    override suspend fun getByIdForUser(
        id: String,
        userId: String,
    ): TagEntity? = store.value[id]?.takeIf { it.userId == userId && it.deletedAt == null }

    override suspend fun findByNameForUser(
        userId: String,
        name: String,
    ): TagEntity? =
        store.value.values.firstOrNull {
            it.userId == userId && it.deletedAt == null &&
                it.name.equals(
                    name,
                    ignoreCase = true,
                )
        }

    override suspend fun upsert(tag: TagEntity) {
        store.update { it + (tag.id to tag) }
    }

    override suspend fun softDeleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int {
        val entity = store.value[id]
        return if (entity != null && entity.userId == userId) {
            mutate(id) { it.copy(deletedAt = ts, updatedAt = ts) }
            1
        } else {
            0
        }
    }

    override suspend fun restoreForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int {
        val entity = store.value[id]
        return if (entity != null && entity.userId == userId && entity.deletedAt != null) {
            mutate(id) { it.copy(deletedAt = null, updatedAt = ts) }
            1
        } else {
            0
        }
    }

    override suspend fun listAllForUser(userId: String): List<TagEntity> =
        store.value.values.filter { it.userId == userId }

    /**
     * The profile wipe reaches every row the profile owns, trashed ones included.
     * A fake that swept only the live rows would hide the defect the wipe exists
     * to fix.
     */
    override suspend fun deleteAllForUser(userId: String): Int {
        val doomed = store.value.values.filter { it.userId == userId }
        store.update { map -> map.filterValues { it.userId != userId } }
        return doomed.size
    }

    /**
     * The single-row counterpart of [deleteAllForUser]: one tag of one profile,
     * and nothing else.
     */
    override suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int {
        val existing = store.value[id] ?: return 0
        if (existing.userId != userId) return 0
        store.update { it - id }
        return 1
    }

    override suspend fun listByGroupForUser(
        groupId: String,
        userId: String,
    ): List<TagEntity> =
        store.value.values.filter { it.groupId == groupId && it.userId == userId && it.deletedAt == null }

    override suspend fun clearGroupForUser(
        groupId: String,
        ts: Long,
        userId: String,
    ): Int {
        val members = listByGroupForUser(groupId, userId)
        members.forEach { mutate(it.id) { tag -> tag.copy(groupId = null, updatedAt = ts) } }
        return members.size
    }

    private fun mutate(
        id: String,
        fn: (TagEntity) -> TagEntity,
    ) {
        store.update { current ->
            val existing = current[id] ?: return@update current
            current + (id to fn(existing))
        }
    }
}

// ─── SyncOutboxDao ────────────────────────────────────────────────────────────

private class FakeSyncOutboxDao(
    private val store: MutableStateFlow<Map<String, SyncOutboxEntity>>,
    private val shelf: MutableStateFlow<Map<String, SyncDeadLetterEntity>>,
) : SyncOutboxDao {
    override fun watchPendingDocuments(ownerId: String): Flow<List<PendingSyncDocumentRow>> =
        combine(store, shelf) { queued, shelved -> pendingDocumentRows(ownerId, queued.values, shelved.values) }

    override fun watchPending(): Flow<List<SyncOutboxEntity>> = store.map { it.values.sortedBy { it.createdAt } }

    /**
     * Honours both filters the real query does — the owner's, and the backoff's.
     *
     * The owner filter is not decoration. This fake implemented only the backoff one
     * for its whole life, which means a test could put two accounts' rows in one table
     * and still see a "pending" list containing both: precisely the state REQ-UA-019
     * says must not arise, and precisely what a fake that quietly drops half a query's
     * conditions will let a test assert as correct.
     */
    override suspend fun getPending(
        now: Long,
        ownerId: String,
        profileId: String,
    ): List<SyncOutboxEntity> =
        store.value.values
            .filter { it.ownerId == ownerId && it.profileId == profileId }
            .filter { it.claimToken == null }
            .filter {
                val nextAttemptAt = it.nextAttemptAt
                nextAttemptAt == null || nextAttemptAt <= now
            }.sortedBy { it.createdAt }

    /**
     * The account-scoped rows: the ones whose profile id is empty.
     *
     * The account scope holds the rows that belong to the account rather than to
     * one of its profiles — the profile documents. They are offered beside the
     * active profile's rows, and every patch says which scope its row lives in.
     */
    override suspend fun getPendingAccountScope(
        now: Long,
        ownerId: String,
    ): List<SyncOutboxEntity> =
        store.value.values
            .filter { it.ownerId == ownerId && it.profileId.isEmpty() }
            .filter { it.claimToken == null }
            .filter {
                val nextAttemptAt = it.nextAttemptAt
                nextAttemptAt == null || nextAttemptAt <= now
            }.sortedBy { it.createdAt }

    override suspend fun countPendingFor(ownerId: String): Int = store.value.values.count { it.ownerId == ownerId }

    override suspend fun getByPatchId(id: String): SyncOutboxEntity? = store.value[id]

    override suspend fun getByPatchIdInScope(
        patchId: String,
        ownerId: String,
        profileId: String,
    ): SyncOutboxEntity? = store.value[patchId]?.takeIf { it.ownerId == ownerId && it.profileId == profileId }

    override suspend fun getClaimed(
        ownerId: String,
        claimToken: String,
    ): List<SyncOutboxEntity> =
        store.value.values
            .filter { it.ownerId == ownerId && it.claimToken == claimToken }
            .sortedBy { it.createdAt }

    override suspend fun deleteInScope(
        patchId: String,
        ownerId: String,
        profileId: String,
    ): Int {
        val row = store.value[patchId] ?: return 0
        if (row.ownerId != ownerId || row.profileId != profileId) return 0
        store.update { it - patchId }
        return 1
    }

    override suspend fun bumpAttempt(
        patchId: String,
        ownerId: String,
        profileId: String,
        claimToken: String,
    ): Int {
        val row = store.value[patchId] ?: return 0
        if (row.ownerId != ownerId || row.profileId != profileId || row.claimToken != claimToken) return 0
        store.update { current ->
            val existing = current.getValue(patchId)
            current + (patchId to existing.copy(attempts = existing.attempts + 1, claimToken = null))
        }
        return 1
    }

    override suspend fun insertIfAbsent(entity: SyncOutboxEntity): Long {
        if (getByPatchId(entity.patchId) != null) return -1
        insert(entity)
        return 1
    }

    override suspend fun insert(entity: SyncOutboxEntity) {
        store.update { it + (entity.patchId to entity) }
    }

    override suspend fun insertAll(entities: List<SyncOutboxEntity>) {
        store.update { current -> entities.fold(current) { acc, e -> acc + (e.patchId to e) } }
    }

    override suspend fun delete(id: String) {
        store.update { it - id }
    }

    override suspend fun markFailed(
        id: String,
        error: String,
        nextAttemptAt: Long,
        claimToken: String?,
    ) {
        store.update { current ->
            val existing = current[id] ?: return@update current
            if (existing.claimToken != null && existing.claimToken != claimToken) return@update current
            current + (
                id to
                    existing.copy(
                        attempts = existing.attempts + 1,
                        lastError = error,
                        nextAttemptAt = nextAttemptAt,
                        claimToken = null,
                    )
            )
        }
    }

    override suspend fun attemptsOf(id: String): Int? = store.value[id]?.attempts

    override suspend fun claim(
        ids: List<String>,
        ownerId: String,
        token: String,
    ) {
        store.update { current ->
            current.mapValues { (k, v) ->
                if (k in ids && v.ownerId == ownerId && v.claimToken == null) v.copy(claimToken = token) else v
            }
        }
    }

    override suspend fun release(
        ids: List<String>,
        ownerId: String,
        token: String,
    ) {
        store.update { current ->
            current.mapValues { (k, v) ->
                if (k in ids && v.ownerId == ownerId && v.claimToken == token) v.copy(claimToken = null) else v
            }
        }
    }

    override suspend fun deleteByEntity(
        ownerId: String,
        profileId: String,
        entityId: String,
    ) {
        store.update {
            it.filterValues { e ->
                e.ownerId != ownerId || e.profileId != profileId || e.entityId != entityId
            }
        }
    }

    override suspend fun deleteByEntities(
        ownerId: String,
        profileId: String,
        entityIds: List<String>,
    ): Int {
        val doomed =
            store.value.values.count {
                it.ownerId == ownerId && it.profileId == profileId && it.entityId in entityIds
            }
        store.update {
            it.filterValues { e ->
                e.ownerId != ownerId || e.profileId != profileId || e.entityId !in entityIds
            }
        }
        return doomed
    }

    /** `DELETE FROM sync_outbox WHERE owner_id = :ownerId` — every profile's patches of that owner. */
    override suspend fun deleteForOwner(ownerId: String): Int {
        val doomed = store.value.values.filter { it.ownerId == ownerId }
        store.update { current -> current.filterValues { it.ownerId != ownerId } }
        return doomed.size
    }

    override suspend fun countForOwner(ownerId: String): Int = store.value.values.count { it.ownerId == ownerId }

    override suspend fun countForScope(
        ownerId: String,
        profileId: String,
    ): Int = store.value.values.count { it.ownerId == ownerId && it.profileId == profileId }

    override suspend fun clearAll() {
        store.value = emptyMap()
    }
}

private class FakeSyncDeadLetterDao(
    private val store: MutableStateFlow<Map<String, SyncDeadLetterEntity>>,
    private val deletedProfiles: MutableStateFlow<Set<String>>,
    private val lifetimes: FakeIncarnations,
) : SyncDeadLetterDao {
    /**
     * `SELECT EXISTS(SELECT 1 FROM profiles WHERE id = :profileId)` — the profile's row
     * is the truth about a profile's life, and the fake reads the same registry the
     * real database keeps: a profile that was deleted is gone, and a write under it is
     * refused.
     */
    override suspend fun ownerIncarnation(ownerId: String): OwnerIncarnation? = lifetimes.owners[ownerId]

    override suspend fun profileIncarnation(profileId: String): ProfileIncarnation? = lifetimes.profiles[profileId]

    override suspend fun profileRowExists(profileId: String): Boolean = profileId !in deletedProfiles.value

    override fun watch(): Flow<List<SyncDeadLetterEntity>> =
        store.map { it.values.sortedByDescending { e -> e.failedAt } }

    override fun watchCount(): Flow<Int> = store.map { it.size }

    override suspend fun getAll(): List<SyncDeadLetterEntity> = store.value.values.sortedByDescending { it.failedAt }

    override suspend fun getByPatchId(id: String): SyncDeadLetterEntity? = store.value[id]

    override suspend fun outboundForOwner(ownerId: String): List<SyncDeadLetterEntity> =
        store.value.values
            .filter {
                it.ownerId == ownerId &&
                    !it.patchId.startsWith(
                        SyncDeadLetterEntity.INBOUND_PREFIX,
                    ) &&
                    !it.patchId.startsWith(
                        SyncDeadLetterEntity.REJECTED_PREFIX,
                    )
            }.sortedWith(compareBy({ it.createdAt }, { it.patchId }))

    override suspend fun rejectedForOwner(ownerId: String): List<SyncDeadLetterEntity> =
        store.value.values
            .filter {
                it.ownerId == ownerId &&
                    SyncDeadLetterEntity.isRejectedKey(it.patchId)
            }.sortedWith(compareBy({ it.createdAt }, { it.patchId }))

    override suspend fun countRejectedForOwner(ownerId: String): Int =
        store.value.values.count {
            it.ownerId == ownerId && SyncDeadLetterEntity.isRejectedKey(it.patchId)
        }

    override suspend fun countReturnableForOwner(ownerId: String): Int =
        store.value.values.count {
            it.ownerId == ownerId &&
                !SyncDeadLetterEntity.isInboundKey(it.patchId) &&
                !SyncDeadLetterEntity.isRejectedKey(it.patchId)
        }

    override suspend fun deleteRejectedForEntity(
        ownerId: String,
        profileId: String,
        entityType: String,
        entityId: String,
    ): Int {
        val doomed =
            store.value.values.filter {
                it.ownerId == ownerId &&
                    it.profileId == profileId &&
                    it.entityType == entityType &&
                    it.entityId == entityId &&
                    SyncDeadLetterEntity.isRejectedKey(it.patchId)
            }
        store.update { current -> current.filterValues { it !in doomed } }
        return doomed.size
    }

    override suspend fun insert(entity: SyncDeadLetterEntity) {
        store.update { it + (entity.patchId to entity) }
    }

    /**
     * `DELETE FROM sync_dead_letter WHERE patch_id = :id AND patch_id NOT LIKE 'pull:%'
     * AND patch_id NOT LIKE 'reject:%'` — an inbound row is not a patch that can be put
     * back on the outbox, and a terminally rejected one is not waiting to go back
     * either: it is waiting for the user. The delete refuses both, the way the real
     * statement does.
     */
    override suspend fun delete(id: String): Int {
        if (SyncDeadLetterEntity.isInboundKey(id)) return 0
        if (SyncDeadLetterEntity.isRejectedKey(id)) return 0
        val present = store.value.containsKey(id)
        store.update { it - id }
        return if (present) 1 else 0
    }

    /** `DELETE FROM sync_dead_letter WHERE owner_id = :ownerId` — the shelf holds several owners at once. */
    override suspend fun deleteForOwner(ownerId: String): Int {
        val doomed = store.value.values.filter { it.ownerId == ownerId }
        store.update { current -> current.filterValues { it.ownerId != ownerId } }
        return doomed.size
    }

    override suspend fun countForOwner(ownerId: String): Int = store.value.values.count { it.ownerId == ownerId }

    /**
     * `INSERT ... ON CONFLICT DO NOTHING` — an inbound row is written once, and a
     * second write of the same key is ignored rather than replacing it.
     *
     * @return the new row's id, or -1 when the row was already there.
     */
    override suspend fun insertInbound(entity: SyncDeadLetterEntity): Long {
        if (store.value.containsKey(entity.patchId)) return -1L
        store.update { it + (entity.patchId to entity) }
        return 1L
    }

    /**
     * `UPDATE ... SET attempts = attempts + 1 WHERE patch_id = :id AND owner_id =
     * :ownerId AND patch_id LIKE 'pull:%'` — the owner filter is the guard, so another
     * account's key is not counted, and the kind filter is the second one: the delivery
     * count belongs to the inbound rows, and an outbound patch's `attempts` is the
     * failed-delivery count that decides when the user's own patch is shelved. A bump
     * that reached it would spend the retry budget without a delivery failing.
     */
    override suspend fun bumpInboundDelivery(
        id: String,
        ownerId: String,
    ): Int {
        val row = store.value[id] ?: return 0
        if (row.ownerId != ownerId) return 0
        if (!SyncDeadLetterEntity.isInboundKey(id)) return 0
        store.update { current -> current + (id to row.copy(attempts = row.attempts + 1)) }
        return 1
    }

    /**
     * The newest `keep` inbound rows of the owner survive; the older ones go, and
     * an outbound patch is never touched.
     *
     * `protectedPatchId` is the row the caller has just written: it survives the
     * trim and is counted among the `keep` rows that stay. `failed_at` alone
     * cannot decide which rows are the newest — it has millisecond resolution, so
     * rows tie, and a tie among them is not ordered by SQLite — so the protected
     * row sorts first and `patch_id` breaks the rest of the ties.
     */
    override suspend fun trimInboundForOwnerRows(
        ownerId: String,
        keep: Int,
        protectedPatchId: String,
    ): Int {
        val survivors =
            store.value.values
                .filter { it.ownerId == ownerId && SyncDeadLetterEntity.isInboundKey(it.patchId) }
                .sortedWith(
                    compareByDescending<SyncDeadLetterEntity> { it.patchId == protectedPatchId }
                        .thenByDescending { it.failedAt }
                        .thenByDescending { it.patchId },
                ).take(keep)
                .map { it.patchId }
                .toSet()
        val doomed =
            store.value.values.filter {
                it.ownerId == ownerId &&
                    SyncDeadLetterEntity.isInboundKey(it.patchId) &&
                    it.patchId !in survivors
            }
        if (doomed.isEmpty()) return 0
        val doomedIds = doomed.map { it.patchId }.toSet()
        store.update { current -> current.filterKeys { it !in doomedIds } }
        return doomed.size
    }

    /** `SELECT COUNT(*) ... WHERE patch_id = :id AND owner_id = :ownerId`. */
    override suspend fun countShelvedRow(
        id: String,
        ownerId: String,
    ): Int = store.value.values.count { it.patchId == id && it.ownerId == ownerId }

    /** The outbound-only delete refuses an inbound key, a refusal, or a row of another owner. */
    override suspend fun deleteOutbound(
        id: String,
        ownerId: String,
    ): Int {
        if (SyncDeadLetterEntity.isInboundKey(id)) return 0
        if (SyncDeadLetterEntity.isRejectedKey(id)) return 0
        val previous = store.getAndUpdate { rows -> if (rows[id]?.ownerId == ownerId) rows - id else rows }
        return if (previous[id]?.ownerId == ownerId) 1 else 0
    }

    /** The owner's outbound patches — the ones that could be put back. */
    override suspend fun countOutboundForOwner(ownerId: String): Int =
        store.value.values.count {
            it.ownerId == ownerId && !SyncDeadLetterEntity.isInboundKey(it.patchId)
        }

    /** The owner's inbound unreadable events — the ones that cannot be retried. */
    override suspend fun countInboundForOwner(ownerId: String): Int =
        store.value.values.count {
            it.ownerId == ownerId && SyncDeadLetterEntity.isInboundKey(it.patchId)
        }

    override suspend fun clearAll() {
        store.value = emptyMap()
    }
}

/**
 * In-memory [SyncStateDao], keyed by (owner, profile).
 *
 * The composite key is the point of the class, so it is modelled as a real map key
 * rather than a filter over a flat row list — a fake that cannot express the
 * distinction is a fake that cannot test the thing the table exists for.
 */
private class FakeSyncStateDao(
    private val store: MutableStateFlow<Map<SyncScope, SyncStateEntity>>,
    private val deletedProfiles: MutableStateFlow<Set<String>>,
    private val lifetimes: FakeIncarnations,
    private val outbox: MutableStateFlow<Map<String, SyncOutboxEntity>>,
    private val shelf: MutableStateFlow<Map<String, SyncDeadLetterEntity>>,
) : SyncStateDao {
    /**
     * `SELECT EXISTS(SELECT 1 FROM profiles WHERE id = :profileId)` — the profile's row
     * is the truth about a profile's life, and the fake reads the same registry the
     * real database keeps: a profile that was deleted is gone, and a write under it is
     * refused.
     */
    override suspend fun hasPendingChanges(ownerId: String): Boolean =
        outbox.value.values.any { it.ownerId == ownerId } ||
            shelf.value.values.any {
                it.ownerId == ownerId &&
                    !it.patchId.startsWith(SyncDeadLetterEntity.INBOUND_PREFIX)
            }

    override suspend fun ownerIncarnation(ownerId: String): OwnerIncarnation? = lifetimes.owners[ownerId]

    override suspend fun profileIncarnation(profileId: String): ProfileIncarnation? = lifetimes.profiles[profileId]

    override suspend fun profileRowExists(profileId: String): Boolean = profileId !in deletedProfiles.value

    override suspend fun createOwnerIncarnation(ownerId: String) {
        lifetimes.owners.getOrPut(ownerId) { OwnerIncarnation(ownerId, lifetimes.next(), true) }
    }

    override suspend fun rotateOwnerIncarnation(ownerId: String) {
        lifetimes.owners[ownerId] = OwnerIncarnation(ownerId, lifetimes.next(), false)
    }

    override suspend fun profileIncarnations(): List<ProfileIncarnation> = lifetimes.profiles.values.toList()

    private fun key(
        ownerId: String,
        profileId: String,
    ) = SyncScope(ownerId, profileId)

    override suspend fun get(
        ownerId: String,
        profileId: String,
    ): SyncStateEntity? = store.value[key(ownerId, profileId)]

    override fun observe(
        ownerId: String,
        profileId: String,
    ): Flow<SyncStateEntity?> = store.map { it[key(ownerId, profileId)] }

    override suspend fun insertIfAbsent(entity: SyncStateEntity) {
        val k = SyncScope(entity.ownerId, entity.profileId)
        store.update { if (k in it) it else it + (k to entity) }
    }

    override suspend fun setLastLsn(
        ownerId: String,
        profileId: String,
        lsn: Long,
    ) = mutate(ownerId, profileId) { it.copy(lastLsn = lsn) }

    override suspend fun setLastSuccessfulSyncAt(
        ownerId: String,
        profileId: String,
        at: Long,
    ) = mutate(ownerId, profileId) { it.copy(lastSuccessfulSyncAt = at) }

    override suspend fun setDeviceId(
        ownerId: String,
        profileId: String,
        deviceId: String,
    ) = mutate(ownerId, profileId) { it.copy(deviceId = deviceId) }

    override suspend fun setAutoSyncEnabled(
        ownerId: String,
        profileId: String,
        enabled: Boolean,
    ) = mutate(ownerId, profileId) { it.copy(autoSyncEnabled = enabled) }

    override suspend fun setScheduledIntervalMinutes(
        ownerId: String,
        profileId: String,
        minutes: Int,
    ) = mutate(ownerId, profileId) { it.copy(scheduledIntervalMinutes = minutes) }

    override suspend fun setEnabledTriggers(
        ownerId: String,
        profileId: String,
        triggers: String,
    ) = mutate(ownerId, profileId) { it.copy(enabledTriggers = triggers) }

    override suspend fun setSeedCompleted(
        ownerId: String,
        profileId: String,
        completed: Boolean,
    ) = mutate(ownerId, profileId) { it.copy(seedCompleted = completed) }

    override suspend fun setAttachmentsSyncEnabled(
        ownerId: String,
        profileId: String,
        enabled: Boolean,
    ) = mutate(ownerId, profileId) { it.copy(attachmentsSyncEnabled = enabled) }

    override suspend fun clearAll() {
        store.value = emptyMap()
    }

    override suspend fun deleteForOwner(ownerId: String) {
        store.update { rows -> rows.filterKeys { it.ownerId != ownerId } }
    }

    private fun mutate(
        ownerId: String,
        profileId: String,
        fn: (SyncStateEntity) -> SyncStateEntity,
    ) {
        val k = key(ownerId, profileId)
        store.update { current ->
            val existing = current[k] ?: SyncStateEntity(ownerId = ownerId, profileId = profileId)
            current + (k to fn(existing))
        }
    }
}

/**
 * Composite key of [SyncShadowEntity], modelled as a real key rather than a filter.
 *
 * Two entities of the same type under two profiles share a type and nothing else;
 * a fake that stored rows in a list keyed by entity id could not tell them apart.
 */
private data class SyncShadowKey(
    val ownerId: String,
    val profileId: String,
    val entityType: String,
    val entityId: String,
)

/**
 * In-memory [SyncShadowDao].
 *
 * The `AND in_flight_patch_id = :patchId` guard on [confirm] and [release] is
 * reproduced rather than approximated: it is the entire reason a stale response
 * cannot promote a superseded patch's state, and a fake without it would let a test
 * assert that the guard works.
 */
private class FakeSyncShadowDao(
    private val store: MutableStateFlow<Map<SyncShadowKey, SyncShadowEntity>>,
    private val deletedProfiles: MutableStateFlow<Set<String>>,
    private val lifetimes: FakeIncarnations,
) : SyncShadowDao {
    /**
     * `SELECT EXISTS(SELECT 1 FROM profiles WHERE id = :profileId)` — the profile's row
     * is the truth about a profile's life, and the fake reads the same registry the
     * real database keeps: a profile that was deleted is gone, and a write under it is
     * refused.
     */
    override suspend fun ownerIncarnation(ownerId: String): OwnerIncarnation? = lifetimes.owners[ownerId]

    override suspend fun profileIncarnation(profileId: String): ProfileIncarnation? = lifetimes.profiles[profileId]

    override suspend fun profileRowExists(profileId: String): Boolean = profileId !in deletedProfiles.value

    private fun key(
        ownerId: String,
        profileId: String,
        entityType: String,
        entityId: String,
    ) = SyncShadowKey(ownerId, profileId, entityType, entityId)

    override suspend fun get(
        ownerId: String,
        profileId: String,
        entityType: String,
        entityId: String,
    ): SyncShadowEntity? = store.value[key(ownerId, profileId, entityType, entityId)]

    override suspend fun upsert(entity: SyncShadowEntity) {
        val k = key(entity.ownerId, entity.profileId, entity.entityType, entity.entityId)
        store.value = store.value + (k to entity)
    }

    override suspend fun insertIfAbsent(entity: SyncShadowEntity): Long {
        val k = key(entity.ownerId, entity.profileId, entity.entityType, entity.entityId)
        if (store.value.containsKey(k)) return -1
        store.value = store.value + (k to entity)
        return 1
    }

    override suspend fun confirmPulled(
        ownerId: String,
        profileId: String,
        entityType: String,
        entityId: String,
        json: String,
        version: Long,
    ): Int {
        val k = key(ownerId, profileId, entityType, entityId)
        val row = store.value[k] ?: return 0
        // The guard of the real statement: a shadow that holds a newer confirmed
        // version is not written over.
        if (row.serverVersion > version) return 0
        store.value = store.value + (k to row.copy(confirmedJson = json, serverVersion = version))
        return 1
    }

    override suspend fun getAll(
        ownerId: String,
        profileId: String,
        entityIds: List<String>,
    ): List<SyncShadowEntity> =
        store.value.values.filter {
            it.ownerId == ownerId && it.profileId == profileId && it.entityId in entityIds
        }

    override suspend fun upsertAll(entities: List<SyncShadowEntity>) {
        store.value =
            entities.fold(store.value) { acc, e ->
                acc + (key(e.ownerId, e.profileId, e.entityType, e.entityId) to e)
            }
    }

    override suspend fun updateConfirmed(
        ownerId: String,
        profileId: String,
        entityType: String,
        entityId: String,
        json: String,
    ): Int {
        val k = key(ownerId, profileId, entityType, entityId)
        val row = store.value[k] ?: return 0
        store.value = store.value + (k to row.copy(confirmedJson = json))
        return 1
    }

    override suspend fun confirm(
        ownerId: String,
        profileId: String,
        entityType: String,
        entityId: String,
        patchId: String,
        json: String,
        serverVersion: Long?,
    ): Int =
        mutateIfOwned(ownerId, profileId, entityType, entityId, patchId) { row ->
            // The COALESCE in the real query, reproduced: a response with no version must
            // not reset one the client already had, or the next patch claims the server has
            // never seen the row.
            row.copy(
                confirmedJson = json,
                inFlightJson = null,
                inFlightPatchId = null,
                serverVersion = serverVersion ?: row.serverVersion,
            )
        }

    override suspend fun release(
        ownerId: String,
        profileId: String,
        entityType: String,
        entityId: String,
        patchId: String,
    ): Int =
        mutateIfOwned(ownerId, profileId, entityType, entityId, patchId) { row ->
            row.copy(inFlightJson = null, inFlightPatchId = null)
        }

    /**
     * Applies [transform] only while [patchId] still owns the in-flight marker, and
     * reports whether it did — the same contract the SQL guard gives.
     */
    private fun mutateIfOwned(
        ownerId: String,
        profileId: String,
        entityType: String,
        entityId: String,
        patchId: String,
        transform: (SyncShadowEntity) -> SyncShadowEntity,
    ): Int {
        val k = key(ownerId, profileId, entityType, entityId)
        val row = store.value[k]
        if (row == null || row.inFlightPatchId != patchId) return 0
        store.value = store.value + (k to transform(row))
        return 1
    }

    override suspend fun clearScope(
        ownerId: String,
        profileId: String,
    ) {
        store.update { current -> current.filterKeys { it.ownerId != ownerId || it.profileId != profileId } }
    }

    /**
     * `DELETE FROM sync_shadow WHERE owner_id = :ownerId`.
     *
     * Deliberately not scoped by profile, unlike [clearScope]: the real query takes every
     * profile of the owner, and a leftover shadow on another profile would make that
     * profile's next sync believe the server confirmed rows the device no longer holds.
     */
    override suspend fun deleteForOwner(ownerId: String): Int {
        val doomed = store.value.count { it.key.ownerId == ownerId }
        store.update { current -> current.filterKeys { it.ownerId != ownerId } }
        return doomed
    }

    override suspend fun countForOwner(ownerId: String): Int = store.value.count { it.key.ownerId == ownerId }

    override suspend fun clearAll() {
        store.value = emptyMap()
    }
}

// ─── AttachmentDao ────────────────────────────────────────────────────────────

private class FakeAttachmentDao(private val store: MutableStateFlow<Map<String, AttachmentEntity>>) : AttachmentDao {
    // ─── UserId-scoped reads (Phase 2.8 fix) ──────────────────────────────────
    override fun watchByTaskForUser(
        taskId: String,
        userId: String,
    ): Flow<List<AttachmentEntity>> =
        store.map {
            it.values
                .filter { a -> a.taskId == taskId && a.userId == userId && a.deletedAt == null }
                .sortedByDescending { it.createdAt }
        }

    override fun watchAll(userId: String): Flow<List<AttachmentEntity>> =
        store.map {
            it.values
                .filter { a -> a.userId == userId && a.deletedAt == null }
                .sortedByDescending { it.createdAt }
        }

    override suspend fun getById(
        id: String,
        userId: String,
    ): AttachmentEntity? = store.value[id]?.takeIf { a -> a.userId == userId && a.deletedAt == null }

    override fun watchByIdForUser(
        id: String,
        userId: String,
    ): Flow<AttachmentEntity?> =
        store.map {
            it[id]?.takeIf { a ->
                a.userId ==
                    userId
            }
        }

    override fun watchBySyncStatusForUser(
        status: String,
        userId: String,
    ): Flow<List<AttachmentEntity>> =
        store.map { it.values.filter { a -> a.syncStatus == status && a.userId == userId && a.deletedAt == null } }

    // ─── Legacy ────────────────────────────────────────────────────────────────
    override suspend fun upsert(entity: AttachmentEntity) {
        store.update { it + (entity.id to entity) }
    }

    override suspend fun softDeleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int {
        val entity = store.value[id]
        if (entity == null || entity.userId != userId) return 0
        mutate(id) { it.copy(deletedAt = ts, updatedAt = ts) }
        return 1
    }

    override suspend fun restoreForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int {
        val entity = store.value[id]
        if (entity == null || entity.userId != userId || entity.deletedAt == null) return 0
        mutate(id) { it.copy(deletedAt = null, updatedAt = ts) }
        return 1
    }

    override suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int {
        val entity = store.value[id]
        if (entity == null || entity.userId != userId) return 0
        store.update { it - id }
        return 1
    }

    override suspend fun listAllForUser(userId: String): List<AttachmentEntity> =
        store.value.values.filter { it.userId == userId }

    override suspend fun listByLocalPath(localPath: String): List<AttachmentEntity> =
        store.value.values.filter { it.localPath == localPath && it.deletedAt == null }

    override suspend fun listDeletedForUser(userId: String): List<AttachmentEntity> =
        store.value.values.filter { it.userId == userId && it.deletedAt != null }

    override suspend fun deleteDeletedBefore(
        userId: String,
        before: Long,
    ): Int {
        val doomed =
            store.value.values.filter {
                it.userId == userId && it.deletedAt != null && (it.deletedAt ?: 0L) < before
            }
        store.update { map ->
            map.filterValues {
                !(it.userId == userId && it.deletedAt != null && (it.deletedAt ?: 0L) < before)
            }
        }
        return doomed.size
    }

    /**
     * The profile wipe reaches every row the profile owns, trashed ones included.
     */
    override suspend fun deleteAllForUser(userId: String): Int {
        val doomed = store.value.values.filter { it.userId == userId }
        store.update { map -> map.filterValues { it.userId != userId } }
        return doomed.size
    }

    private fun mutate(
        id: String,
        fn: (AttachmentEntity) -> AttachmentEntity,
    ) {
        store.update { current ->
            val existing = current[id] ?: return@update current
            current + (id to fn(existing))
        }
    }
}

// ─── AttachmentCleanupDao ───────────────────────────────────────────────────

private class FakeAttachmentCleanupDao : AttachmentCleanupDao {
    val rows = mutableListOf<AttachmentCleanupEntity>()

    override suspend fun listAll(): List<AttachmentCleanupEntity> = rows.sortedBy { it.localPath }

    override suspend fun insert(entity: AttachmentCleanupEntity) {
        rows.removeAll { it.localPath == entity.localPath }
        rows.add(entity)
    }

    override suspend fun delete(localPath: String): Int {
        val index = rows.indexOfFirst { it.localPath == localPath }
        return if (index >= 0) {
            rows.removeAt(index)
            1
        } else {
            0
        }
    }
}

// ─── ProfileCleanupObligationDao ───────────────────────────────────────────────

/**
 * In-memory stand-in for [ProfileCleanupObligationDao].
 *
 * Mirrors the real predicates: the rows are listed oldest first, an insert replaces
 * the row with the same identity, and a delete removes exactly one row and says how
 * many it removed.
 */
private class FakeProfileCleanupObligationDao : ProfileCleanupObligationDao {
    private val rows = mutableListOf<ProfileCleanupObligationEntity>()

    override suspend fun listAll(): List<ProfileCleanupObligationEntity> = rows.sortedBy { it.createdAt }

    override suspend fun insert(entity: ProfileCleanupObligationEntity) {
        rows.removeAll { it.id == entity.id }
        rows.add(entity)
    }

    override suspend fun delete(
        id: String,
        scopedUserId: String,
    ): Int {
        val index = rows.indexOfFirst { it.id == id && it.scopedUserId == scopedUserId }
        return if (index >= 0) {
            rows.removeAt(index)
            1
        } else {
            0
        }
    }
}

// ─── AttachmentAnnotationDao ──────────────────────────────────────────────────

/**
 * In-memory stand-in for [AttachmentAnnotationDao].
 *
 * Mirrors the real predicates rather than returning the whole store: a fake that dropped
 * the `user_id` filter would let a repository bug pass here and fail on a device.
 */
private class FakeAttachmentAnnotationDao(
    private val store: MutableStateFlow<Map<String, AttachmentAnnotationEntity>>,
) : AttachmentAnnotationDao {
    override fun watchByAttachmentForUser(
        attachmentId: String,
        userId: String,
    ): Flow<List<AttachmentAnnotationEntity>> =
        store.map {
            it.values
                .filter { a -> a.attachmentId == attachmentId && a.userId == userId && a.deletedAt == null }
                .sortedBy { it.createdAt }
        }

    override suspend fun getByIdForUser(
        id: String,
        userId: String,
    ): AttachmentAnnotationEntity? = store.value[id]?.takeIf { it.userId == userId && it.deletedAt == null }

    override suspend fun listAllForUser(userId: String): List<AttachmentAnnotationEntity> =
        store.value.values.filter { it.userId == userId }

    /**
     * The profile wipe reaches every row the profile owns, trashed ones included.
     */
    override suspend fun deleteAllForUser(userId: String): Int {
        val doomed = store.value.values.filter { it.userId == userId }
        store.update { map -> map.filterValues { it.userId != userId } }
        return doomed.size
    }

    /**
     * The single-row counterpart of [deleteAllForUser]: one annotation of one
     * profile, and nothing else.
     */
    override suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int {
        val existing = store.value[id] ?: return 0
        if (existing.userId != userId) return 0
        store.update { it - id }
        return 1
    }

    override suspend fun upsert(entity: AttachmentAnnotationEntity) {
        store.update { it + (entity.id to entity) }
    }

    override suspend fun updateNoteForUser(
        id: String,
        note: String,
        ts: Long,
        userId: String,
    ): Int {
        val entity = store.value[id]
        if (entity == null || entity.userId != userId || entity.deletedAt != null) return 0
        store.update { it + (id to entity.copy(note = note, updatedAt = ts)) }
        return 1
    }

    override suspend fun softDeleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int {
        val entity = store.value[id]
        if (entity == null || entity.userId != userId || entity.deletedAt != null) return 0
        store.update { it + (id to entity.copy(deletedAt = ts, updatedAt = ts)) }
        return 1
    }
}

// ─── ReminderDao ──────────────────────────────────────────────────────────────

private class FakeProjectReminderDao(
    private val store: MutableStateFlow<Map<Pair<String, String>, ProjectReminderEntity>>,
) : ProjectReminderDao {
    override fun watchAll(userId: String): Flow<List<ProjectReminderEntity>> =
        store.map { it.values.filter { r -> r.userId == userId }.sortedBy { it.fireAt } }

    override fun watchByProject(
        projectId: String,
        userId: String,
    ): Flow<List<ProjectReminderEntity>> =
        store.map {
            it.values.filter { r -> r.projectId == projectId && r.userId == userId }.sortedBy { r -> r.fireAt }
        }

    override fun getDueBefore(
        now: Long,
        userId: String,
    ): Flow<List<ProjectReminderEntity>> =
        store.map { it.values.filter { r -> r.fireAt <= now && r.userId == userId }.sortedBy { r -> r.fireAt } }

    override fun getRecentDueBefore(
        now: Long,
        userId: String,
        limit: Int,
    ): Flow<List<ProjectReminderEntity>> =
        store.map {
            it.values
                .filter { r -> r.fireAt <= now && r.userId == userId }
                .sortedByDescending { r -> r.fireAt }
                .take(limit)
        }

    override suspend fun upsert(reminder: ProjectReminderEntity) {
        store.update { it + ((reminder.userId to reminder.id) to reminder) }
    }

    override suspend fun delete(
        id: String,
        userId: String,
    ) {
        store.update { it - (userId to id) }
    }

    override suspend fun deleteByProject(
        projectId: String,
        userId: String,
    ) {
        store.update { m -> m.filterValues { !(it.projectId == projectId && it.userId == userId) } }
    }

    override suspend fun getById(
        id: String,
        userId: String,
    ): ProjectReminderEntity? = store.value[(userId to id)]

    override fun watchByIdForUser(
        id: String,
        userId: String,
    ): Flow<ProjectReminderEntity?> = store.map { it[userId to id] }

    override suspend fun setLastFiredAt(
        id: String,
        userId: String,
        lastFiredAt: Long,
        updatedAt: Long,
    ) {
        store.update { m ->
            m[(userId to id)]?.let { e ->
                m + (
                    (userId to id) to
                        e.copy(
                            lastFiredAt = lastFiredAt,
                            updatedAt = updatedAt,
                        )
                )
            }
                ?: m
        }
    }

    override suspend fun listAllForUser(userId: String): List<ProjectReminderEntity> =
        store.value.values.filter { it.userId == userId }

    /**
     * The profile wipe reaches every row the profile owns.
     */
    override suspend fun deleteAllForUser(userId: String): Int {
        val doomed = store.value.values.filter { it.userId == userId }
        store.update { map -> map.filterValues { it.userId != userId } }
        return doomed.size
    }
}

private class FakeReminderDao(
    private val store:
        MutableStateFlow<Map<Pair<String, String>, com.singularity.todo.core.database.TaskReminderEntity>>,
) : ReminderDao {
    override fun watchAll(userId: String): Flow<List<com.singularity.todo.core.database.TaskReminderEntity>> =
        store.map { it.values.filter { r -> r.userId == userId }.sortedBy { it.fireAt } }

    // The one cross-profile read in this table. Unfiltered on purpose — a fake that
    // filtered here would make the alarm re-arm look correct while the real DAO query
    // silently dropped another profile's reminders.
    override fun watchAllProfiles(): Flow<List<com.singularity.todo.core.database.TaskReminderEntity>> =
        store.map { it.values.sortedBy { r -> r.fireAt } }

    override fun watchByTask(
        taskId: String,
        userId: String,
    ): Flow<List<com.singularity.todo.core.database.TaskReminderEntity>> =
        store.map { it.values.filter { r -> r.taskId == taskId && r.userId == userId }.sortedBy { it.fireAt } }

    override fun getDueBefore(
        now: Long,
        userId: String,
    ): Flow<List<com.singularity.todo.core.database.TaskReminderEntity>> =
        store.map { it.values.filter { r -> r.fireAt <= now && r.userId == userId }.sortedBy { it.fireAt } }

    override suspend fun upsert(reminder: com.singularity.todo.core.database.TaskReminderEntity) {
        store.update { it + ((reminder.userId to reminder.id) to reminder) }
    }

    override fun getRecentDueBefore(
        now: Long,
        userId: String,
        limit: Int,
    ): Flow<List<com.singularity.todo.core.database.TaskReminderEntity>> =
        store.map {
            it.values.filter { r -> r.fireAt <= now && r.userId == userId }.sortedBy { r -> -r.fireAt }.take(
                limit,
            )
        }

    override suspend fun delete(
        id: String,
        userId: String,
    ) {
        store.update { it - (userId to id) }
    }

    override suspend fun deleteByTask(
        taskId: String,
        userId: String,
    ) {
        store.update { current ->
            current.filterValues { r -> r.userId != userId || r.taskId != taskId }
        }
    }

    override suspend fun getById(
        id: String,
        userId: String,
    ): com.singularity.todo.core.database.TaskReminderEntity? = store.value[userId to id]

    override fun watchByIdForUser(
        id: String,
        userId: String,
    ): Flow<com.singularity.todo.core.database.TaskReminderEntity?> = store.map { it[userId to id] }

    override fun watchRecurringTaskIds(userId: String): Flow<List<String>> =
        store.map { map ->
            map.values
                .filter { r -> r.userId == userId && r.recurringPattern != null }
                .map { it.taskId }
                .distinct()
        }

    override suspend fun setLastFiredAt(
        id: String,
        userId: String,
        lastFiredAt: Long,
        updatedAt: Long,
    ) {
        store.update { current ->
            val key = userId to id
            val existing = current[key] ?: return@update current
            current + (key to existing.copy(lastFiredAt = lastFiredAt, updatedAt = updatedAt))
        }
    }

    override suspend fun listAllForUser(userId: String): List<com.singularity.todo.core.database.TaskReminderEntity> =
        store.value.values.filter { it.userId == userId }

    /**
     * The profile wipe reaches every row the profile owns.
     */
    override suspend fun deleteAllForUser(userId: String): Int {
        val doomed = store.value.values.filter { it.userId == userId }
        store.update { map -> map.filterValues { it.userId != userId } }
        return doomed.size
    }
}

// ─── CalendarSyncTaskMapDao ───────────────────────────────────────────────────────

private class FakeCalendarSyncTaskMapDao(private val store: MutableStateFlow<Map<String, CalendarSyncTaskMapEntity>>) :
    CalendarSyncTaskMapDao {
    override fun observeAll(userId: String): Flow<List<CalendarSyncTaskMapEntity>> =
        store.map { vals -> vals.values.filter { it.userId == userId } }

    override suspend fun getAll(userId: String): List<CalendarSyncTaskMapEntity> =
        store.value.values.filter { it.userId == userId }

    override suspend fun getEventId(
        taskId: String,
        userId: String,
    ): Long? = store.value[taskId]?.takeIf { it.userId == userId }?.eventId

    override suspend fun getByTaskId(
        taskId: String,
        userId: String,
    ): CalendarSyncTaskMapEntity? = store.value[taskId]?.takeIf { it.userId == userId }

    override suspend fun upsert(entity: CalendarSyncTaskMapEntity) {
        store.update { it + (entity.taskId to entity) }
    }

    override suspend fun delete(
        taskId: String,
        userId: String,
    ) {
        store.update { current ->
            // Only delete if the row belongs to this user
            if (current[taskId]?.userId == userId) current - taskId else current
        }
    }

    override suspend fun deleteByEventId(
        eventId: Long,
        userId: String,
    ) {
        store.update { current ->
            current.filterValues { it.eventId != eventId || it.userId != userId }
        }
    }

    override suspend fun deleteStale(
        taskIds: List<String>,
        userId: String,
    ) {
        store.update { current ->
            // Only keep rows that either (a) are for a different user, or (b) are in the taskIds set
            current.filterValues { it.userId != userId || it.taskId in taskIds }
        }
    }

    override suspend fun clearAll(userId: String) {
        store.update { current ->
            current.filterValues { it.userId != userId }
        }
    }

    override suspend fun deleteLegacyRows() {
        store.update { current ->
            current.filterValues { it.userId != null }
        }
    }
}

// ─── Google Calendar sync DAOs ──────────────────────────────────────────────────

private class FakeCalendarSyncStateDao(
    private val store: MutableStateFlow<Map<Triple<String, String, String>, CalendarSyncStateEntity>>,
) : CalendarSyncStateDao {
    private fun key(
        userId: String,
        provider: String,
        calendarId: String,
    ) = Triple(userId, provider, calendarId)

    override suspend fun get(
        userId: String,
        provider: String,
        calendarId: String,
    ): CalendarSyncStateEntity? = store.value[key(userId, provider, calendarId)]

    override suspend fun upsert(state: CalendarSyncStateEntity) {
        store.update {
            it + (key(state.userId, state.provider, state.calendarId) to state)
        }
    }

    override suspend fun deleteForProvider(
        userId: String,
        provider: String,
    ) {
        store.update { current ->
            current.filterKeys { it.first != userId || it.second != provider }
        }
    }

    /**
     * Drops the token for one calendar only. A fake that reset every calendar would hide
     * the scoping bug this exists to make obvious.
     */
    override suspend fun invalidateToken(
        userId: String,
        provider: String,
        calendarId: String,
    ) {
        store.update { current ->
            current.mapValues { (k, v) ->
                if (k == key(userId, provider, calendarId)) v.copy(nextSyncToken = null) else v
            }
        }
    }
}

private class FakeGoogleEventShadowDao(
    private val store: MutableStateFlow<Map<Triple<String, String, String>, GoogleEventShadowEntity>>,
) : GoogleEventShadowDao {
    override suspend fun get(
        userId: String,
        calendarId: String,
        eventId: String,
    ): GoogleEventShadowEntity? = store.value[Triple(userId, calendarId, eventId)]

    override suspend fun getAll(userId: String): List<GoogleEventShadowEntity> =
        store.value.values.filter { it.userId == userId }

    override fun observeMapped(userId: String): Flow<List<GoogleEventShadowEntity>> =
        store.map { values -> values.values.filter { it.userId == userId && it.taskId != null } }

    override suspend fun upsert(shadow: GoogleEventShadowEntity) {
        store.update { it + (Triple(shadow.userId, shadow.calendarId, shadow.eventId) to shadow) }
    }

    override suspend fun delete(
        userId: String,
        calendarId: String,
        eventId: String,
    ) {
        store.update { it - Triple(userId, calendarId, eventId) }
    }

    override suspend fun deleteNotIn(
        userId: String,
        calendarId: String,
        liveEventIds: List<String>,
    ) {
        store.update { current ->
            // Scoped to this user and this calendar: another profile's rows are not ours to
            // delete even when their event ids are absent from the live set, and neither
            // are another calendar's — a pass over one calendar knows only its own events.
            current.filterValues {
                it.userId != userId || it.calendarId != calendarId || it.eventId in liveEventIds
            }
        }
    }

    override suspend fun deleteAllForUser(userId: String) {
        store.update { current -> current.filterValues { it.userId != userId } }
    }
}

private class FakeCalendarImportEventDao(
    private val store: MutableStateFlow<Map<Triple<String, String, String>, CalendarImportEventEntity>>,
) : CalendarImportEventDao {
    override fun observeUnconverted(userId: String): Flow<List<CalendarImportEventEntity>> =
        store.map { values ->
            values.values
                .filter { it.userId == userId && it.taskId == null }
                .sortedBy { it.startsAt }
        }

    override suspend fun getAll(userId: String): List<CalendarImportEventEntity> =
        store.value.values.filter { it.userId == userId }

    override suspend fun get(
        userId: String,
        calendarId: String,
        eventId: String,
    ): CalendarImportEventEntity? = store.value[Triple(userId, calendarId, eventId)]

    override suspend fun upsert(event: CalendarImportEventEntity) {
        store.update { it + (Triple(event.userId, event.calendarId, event.eventId) to event) }
    }

    override suspend fun delete(
        userId: String,
        calendarId: String,
        eventId: String,
    ) {
        store.update { it - Triple(userId, calendarId, eventId) }
    }

    override suspend fun linkTask(
        userId: String,
        calendarId: String,
        eventId: String,
        taskId: String,
    ) {
        store.update { current ->
            val k = Triple(userId, calendarId, eventId)
            current[k]?.let { current + (k to it.copy(taskId = taskId)) } ?: current
        }
    }

    override suspend fun deleteOlderThan(
        userId: String,
        beforeMs: Long,
    ) {
        store.update { current ->
            current.filterValues { it.userId != userId || (it.startsAt ?: Long.MAX_VALUE) >= beforeMs }
        }
    }

    override suspend fun deleteAllForUser(userId: String) {
        store.update { current -> current.filterValues { it.userId != userId } }
    }
}

// ─── ChecklistDao ───────────────────────────────────────────────────────────────

private class FakeChecklistDao(
    private val store: MutableStateFlow<Map<String, ChecklistItemEntity>>,
    private val tasksStore: MutableStateFlow<Map<String, TaskEntity>>,
) : ChecklistDao {
    override fun watchByTask(taskId: String): Flow<List<ChecklistItemEntity>> =
        store.map { it.values.filter { c -> c.taskId == taskId }.sortedBy { c -> c.sortOrder } }

    override fun watchByTaskForUser(
        taskId: String,
        userId: String,
    ): Flow<List<ChecklistItemEntity>> =
        store.map { items ->
            items.values
                .filter { c -> c.taskId == taskId && tasksStore.value[c.taskId]?.userId == userId }
                .sortedBy { c -> c.sortOrder }
        }

    override suspend fun upsert(item: ChecklistItemEntity) {
        store.update { it + (item.id to item) }
    }

    /**
     * The real DAO scopes these through the owning task's `user_id`. This fake
     * has no task store, so it cannot evaluate ownership and applies the
     * deletion, reporting how many rows it removed.
     */
    override suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int {
        val existed = store.value.containsKey(id)
        store.update { it - id }
        return if (existed) 1 else 0
    }

    override suspend fun deleteByTaskForUser(
        taskId: String,
        userId: String,
    ): Int {
        val before = store.value.values.count { it.taskId == taskId }
        store.update { current -> current.filterValues { c -> c.taskId != taskId } }
        return before
    }

    override suspend fun updateSortOrderForUser(
        itemId: String,
        taskId: String,
        sortOrder: Int,
        updatedAt: Long,
        userId: String,
    ): Int {
        val existing = store.value[itemId] ?: return 0
        if (existing.taskId != taskId) return 0
        if (tasksStore.value[taskId]?.userId != userId) return 0
        store.update { it + (itemId to existing.copy(sortOrder = sortOrder, updatedAt = updatedAt)) }
        return 1
    }

    override suspend fun updateCompletionStatus(
        itemId: String,
        isCompleted: Boolean,
        updatedAt: Long,
        userId: String,
    ): Int {
        val existing = store.value[itemId] ?: return 0
        store.update { it + (itemId to existing.copy(isCompleted = isCompleted, updatedAt = updatedAt)) }
        return 1
    }

    override suspend fun toggleItem(
        itemId: String,
        isCompleted: Boolean,
        updatedAt: Long,
        checkedAt: Long,
        actor: String,
        userId: String,
    ): Int {
        val existing = store.value[itemId] ?: return 0
        store.update {
            it + (
                itemId to
                    existing.copy(
                        isCompleted = isCompleted,
                        updatedAt = updatedAt,
                        checkedBy = actor,
                        checkedAt = checkedAt,
                        rowVersion = existing.rowVersion + 1,
                    )
            )
        }
        return 1
    }

    override suspend fun listAllForUser(userId: String): List<ChecklistItemEntity> {
        val ownedTaskIds =
            tasksStore.value.values
                .filter { it.userId == userId }
                .map { it.id }
                .toSet()
        return store.value.values.filter { it.taskId in ownedTaskIds }
    }

    override suspend fun reorderForUser(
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
}

// ─── LlmUsageDao ────────────────────────────────────────────────────────────────

private class FakeLlmUsageDao(private val store: MutableStateFlow<Map<String, LlmUsageEntity>>) : LlmUsageDao {
    override suspend fun upsert(entity: LlmUsageEntity) {
        store.update { it + (entity.id to entity) }
    }

    override fun observeRecent(
        profileId: String,
        limit: Int,
    ): Flow<List<LlmUsageEntity>> =
        store.map {
            it.values
                .filter { e -> e.profileId == profileId }
                .sortedByDescending { it.createdAt }
                .take(limit)
        }

    override fun observeByDay(
        profileId: String,
        sinceEpochMs: Long,
    ): Flow<List<com.singularity.todo.core.database.DailyUsageRow>> =
        store.map { rows ->
            rows.values
                .filter { it.profileId == profileId && it.createdAt >= sinceEpochMs }
                .groupBy { Instant.fromEpochMilliseconds(it.createdAt).toString().take(10) }
                .map { (date, items) ->
                    com.singularity.todo.core.database.DailyUsageRow(
                        date = date,
                        totalTokens = items.sumOf { it.totalTokens }.toLong(),
                        totalCostMicros = items.mapNotNull { it.costUsdMicros }.takeIf { it.isNotEmpty() }?.sum(),
                        callCount = items.size.toLong(),
                    )
                }.sortedByDescending { it.date }
        }

    override fun observeByTool(profileId: String): Flow<List<com.singularity.todo.core.database.ToolUsageRow>> =
        store.map { rows ->
            rows.values
                .filter { it.profileId == profileId }
                .groupBy { it.toolName }
                .map { (tool, items) ->
                    com.singularity.todo.core.database.ToolUsageRow(
                        toolName = tool,
                        totalTokens = items.sumOf { it.totalTokens }.toLong(),
                        totalCostMicros = items.mapNotNull { it.costUsdMicros }.takeIf { it.isNotEmpty() }?.sum(),
                        callCount = items.size.toLong(),
                    )
                }.sortedByDescending { it.totalTokens }
        }

    override fun observeByModel(profileId: String): Flow<List<com.singularity.todo.core.database.ModelUsageRow>> =
        store.map { rows ->
            rows.values
                .filter { it.profileId == profileId }
                .groupBy { it.modelId }
                .map { (model, items) ->
                    com.singularity.todo.core.database.ModelUsageRow(
                        modelId = model,
                        totalTokens = items.sumOf { it.totalTokens }.toLong(),
                        totalCostMicros = items.mapNotNull { it.costUsdMicros }.takeIf { it.isNotEmpty() }?.sum(),
                        callCount = items.size.toLong(),
                    )
                }.sortedByDescending { it.totalTokens }
        }

    override suspend fun pruneOlderThan(cutoffEpochMs: Long) {
        store.update { it.filterValues { e -> e.createdAt >= cutoffEpochMs } }
    }
}

// ─── ProfileDao ─────────────────────────────────────────────────────────────────

private class FakeIncarnations {
    val owners = mutableMapOf<String, OwnerIncarnation>()
    val profiles = mutableMapOf<String, ProfileIncarnation>()
    private var sequence = 0

    fun next(): String = (++sequence).toString()
}

private class FakeProfileDao(
    private val store: MutableStateFlow<Map<String, ProfileEntity>>,
    private val deletedProfiles: MutableStateFlow<Set<String>>,
    private val lifetimes: FakeIncarnations,
    private val syncState: MutableStateFlow<Map<SyncScope, SyncStateEntity>>,
    private val syncShadow: MutableStateFlow<Map<SyncShadowKey, SyncShadowEntity>>,
    private val shelf: MutableStateFlow<Map<String, SyncDeadLetterEntity>>,
    private val outbox: MutableStateFlow<Map<String, SyncOutboxEntity>>,
) : ProfileDao {
    override fun all(): Flow<List<ProfileEntity>> = store.map { it.values.sortedBy { p -> p.createdAt } }

    override suspend fun getById(id: String): ProfileEntity? = store.value[id]

    override suspend fun getDefault(): ProfileEntity? = store.value.values.find { it.isDefault }

    override suspend fun allNames(): List<String> = store.value.keys.toList()

    override suspend fun findByName(name: String): ProfileEntity? =
        store.value.values.find { it.name.equals(name, ignoreCase = true) }

    override suspend fun upsertProfileRow(profile: ProfileEntity) {
        store.update { it + (profile.id to profile) }
        // A profile that is created again is alive: the delete that took it away
        // does not follow it back.
        deletedProfiles.update { it - profile.id }
    }

    override suspend fun ownerIncarnation(ownerId: String): OwnerIncarnation? = lifetimes.owners[ownerId]

    override suspend fun profileIncarnation(profileId: String): ProfileIncarnation? = lifetimes.profiles[profileId]

    override suspend fun createIncarnation(id: String) {
        lifetimes.profiles.getOrPut(id) { ProfileIncarnation(id, lifetimes.next(), false) }
    }

    override suspend fun countOutboundShelf(
        ownerId: String,
        profileId: String,
    ): Int =
        shelf.value.values.count {
            it.ownerId == ownerId && it.profileId == profileId &&
                !it.patchId.startsWith(
                    "pull:",
                )
        }

    override suspend fun deleteScopedCursor(
        ownerId: String,
        profileId: String,
    ) {
        syncState.update { it - SyncScope(ownerId, profileId) }
    }

    override suspend fun deleteScopedShadow(
        ownerId: String,
        profileId: String,
    ) {
        syncShadow.update { rows -> rows.filterKeys { it.ownerId != ownerId || it.profileId != profileId } }
    }

    override suspend fun deleteScopedShelf(
        ownerId: String,
        profileId: String,
    ) {
        shelf.update { rows -> rows.filterValues { it.ownerId != ownerId || it.profileId != profileId } }
    }

    /** The queue rows of one scope — the same statement the real erase runs. */
    override suspend fun deleteScopedQueue(
        ownerId: String,
        profileId: String,
    ) {
        outbox.update { rows ->
            rows.filterValues { it.ownerId != ownerId || it.profileId != profileId }
        }
    }

    override suspend fun deleteById(id: String) {
        store.update { it - id }
        lifetimes.profiles.remove(id)
        // The delete removes the profile's row, and the row is the truth about the
        // profile's life: the sync layer's guards read it.
        deletedProfiles.update { it + id }
    }

    override suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int {
        val existing = store.value[id] ?: return 0
        if (existing.userId != null && existing.userId != userId) return 0
        store.update { it - id }
        lifetimes.profiles.remove(id)
        deletedProfiles.update { it + id }
        return 1
    }

    override suspend fun count(): Int = store.value.size

    override suspend fun listOwnedBy(userId: String): List<ProfileEntity> =
        store.value.values
            .filter { it.userId == userId }
            .sortedBy { it.createdAt }

    override suspend fun claimUnowned(userId: String): Int {
        var claimed = 0
        store.update { current ->
            current.mapValues { (id, profile) ->
                if (profile.userId == null) {
                    claimed++
                    profile.copy(userId = userId)
                } else {
                    profile
                }
            }
        }
        return claimed
    }

    override suspend fun listAll(): List<ProfileEntity> = store.value.values.toList()
}

// ─── AgendaViewDao ────────────────────────────────────────────────────────────

private class FakeAgendaViewDao(private val store: MutableStateFlow<Map<String, AgendaViewEntity>>) : AgendaViewDao {
    override fun watchAll(userId: String): Flow<List<AgendaViewEntity>> =
        store.map {
            it.values.filter { v -> v.userId == userId }.sortedBy { v -> v.name }
        }

    override fun watchById(
        userId: String,
        id: String,
    ): Flow<AgendaViewEntity?> =
        store.map {
            it.values.find { v -> v.userId == userId && v.id == id }
        }

    override suspend fun getById(
        userId: String,
        id: String,
    ): AgendaViewEntity? = store.value.values.find { v -> v.userId == userId && v.id == id }

    override suspend fun upsert(entity: AgendaViewEntity) {
        store.update { it + (entity.id to entity) }
    }

    override suspend fun delete(
        userId: String,
        id: String,
    ) {
        store.update { current ->
            current.filterValues { v -> !(v.userId == userId && v.id == id) }
        }
    }

    override suspend fun listAllForUser(userId: String): List<AgendaViewEntity> =
        store.value.values.filter { it.userId == userId }

    override suspend fun deleteAllForUser(userId: String): Int {
        val doomed = store.value.values.filter { it.userId == userId }
        store.update { map -> map.filterValues { it.userId != userId } }
        return doomed.size
    }
}

// ─── RemoteConfigDao ────────────────────────────────────────────────────────

private class FakeRemoteConfigDao(private val store: MutableStateFlow<Map<String, RemoteConfigEntity>>) :
    RemoteConfigDao {
    override fun watchDefault(): Flow<RemoteConfigEntity?> = store.map { it["default"] }

    override suspend fun getDefault(): RemoteConfigEntity? = store.value["default"]

    override suspend fun upsert(entity: RemoteConfigEntity) {
        store.update { it + (entity.id to entity) }
    }

    override suspend fun deleteDefault() {
        store.update { it - "default" }
    }
}

// ─── RemoteConfigCacheDao ─────────────────────────────────────────────────────

private class InMemoryRemoteConfigCacheDao(private val store: MutableStateFlow<RemoteConfigCacheEntity?>) :
    RemoteConfigCacheDao {
    override fun watchDefault(): Flow<RemoteConfigCacheEntity?> = store

    override suspend fun getDefault(): RemoteConfigCacheEntity? = store.value

    override suspend fun upsert(entity: RemoteConfigCacheEntity) {
        store.value = entity
    }

    override suspend fun deleteDefault() {
        store.value = null
    }
}

// ─── SavedSearchDao ────────────────────────────────────────────────────────────

private class FakeSavedSearchDao(private val store: MutableStateFlow<Map<String, SavedSearchEntity>>) : SavedSearchDao {
    override fun watchAll(userId: String): Flow<List<SavedSearchEntity>> =
        store.map {
            it.values.filter { v -> v.userId == userId }.sortedBy { v -> v.name }
        }

    override fun watchById(
        userId: String,
        id: String,
    ): Flow<SavedSearchEntity?> =
        store.map {
            it.values.find { v -> v.userId == userId && v.id == id }
        }

    override suspend fun getById(
        userId: String,
        id: String,
    ): SavedSearchEntity? = store.value.values.find { v -> v.userId == userId && v.id == id }

    override suspend fun findByName(
        userId: String,
        name: String,
    ): SavedSearchEntity? =
        store.value.values.find { v -> v.userId == userId && v.name.equals(name, ignoreCase = true) }

    override suspend fun upsert(entity: SavedSearchEntity) {
        store.update { it + (entity.id to entity) }
    }

    override suspend fun delete(
        userId: String,
        id: String,
    ) {
        store.update { current ->
            current.filterValues { v -> !(v.userId == userId && v.id == id) }
        }
    }

    override suspend fun listAllForUser(userId: String): List<SavedSearchEntity> =
        store.value.values.filter { it.userId == userId }

    /**
     * The profile wipe reaches every row the profile owns.
     */
    override suspend fun deleteAllForUser(userId: String): Int {
        val doomed = store.value.values.filter { it.userId == userId }
        store.update { map -> map.filterValues { it.userId != userId } }
        return doomed.size
    }
}

// ─── TagGroupDao ───────────────────────────────────────────────────────────────

private class FakeTagGroupDao(private val store: MutableStateFlow<Map<String, TagGroupEntity>>) : TagGroupDao {
    override fun watchAll(userId: String): Flow<List<TagGroupEntity>> =
        store.map {
            it.values.filter { t -> t.userId == userId }.sortedBy { t -> t.name }
        }

    override fun watchById(id: String): Flow<TagGroupEntity?> = store.map { it[id] }

    override fun watchByIdForUser(
        id: String,
        userId: String,
    ): Flow<TagGroupEntity?> =
        store.map {
            it[id]?.takeIf { t -> t.userId == userId }
        }

    override suspend fun getByIdForUser(
        id: String,
        userId: String,
    ): TagGroupEntity? = store.value.values.find { it.id == id && it.userId == userId }

    override suspend fun upsert(entity: TagGroupEntity) {
        store.update { it + (entity.id to entity) }
    }

    override suspend fun softDeleteForUser(
        id: String,
        ts: Long,
        userId: String,
    ): Int {
        val entity = store.value[id]
        return if (entity != null && entity.userId == userId) {
            store.update { current ->
                val existing = current[id] ?: return@update current
                current + (id to existing.copy(deletedAt = ts, updatedAt = ts))
            }
            1
        } else {
            0
        }
    }

    override suspend fun listAllForUser(userId: String): List<TagGroupEntity> =
        store.value.values.filter { it.userId == userId }

    /**
     * The profile wipe reaches every row the profile owns, trashed ones included.
     */
    override suspend fun deleteAllForUser(userId: String): Int {
        val doomed = store.value.values.filter { it.userId == userId }
        store.update { map -> map.filterValues { it.userId != userId } }
        return doomed.size
    }

    /**
     * The single-row counterpart of [deleteAllForUser]: one tag group of one
     * profile, and nothing else.
     */
    override suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int {
        val existing = store.value[id] ?: return 0
        if (existing.userId != userId) return 0
        store.update { it - id }
        return 1
    }
}

// ─── ProjectInheritedTagGroupDao ───────────────────────────────────────────────

private class FakeProjectInheritedTagGroupDao(
    private val store: MutableStateFlow<List<ProjectInheritedTagGroupCrossRef>>,
    private val projects: MutableStateFlow<Map<String, ProjectEntity>>,
) : ProjectInheritedTagGroupDao {
    override fun watchByProject(
        projectId: String,
        userId: String,
    ): Flow<List<String>> =
        store.map { list ->
            list.filter { it.projectId == projectId }.map { it.tagGroupId }
        }

    override suspend fun getByProject(
        projectId: String,
        userId: String,
    ): List<String> = store.value.filter { it.projectId == projectId }.map { it.tagGroupId }

    /**
     * The real DAO scopes this through the owning project's `user_id`. This fake
     * holds only the join rows, so ownership cannot be evaluated here.
     */
    override suspend fun deleteAllForUser(
        projectId: String,
        userId: String,
    ): Int {
        val before = store.value.count { it.projectId == projectId }
        store.update { list -> list.filter { it.projectId != projectId } }
        return before
    }

    /**
     * The real DAO inserts only when the owning project belongs to [userId]. This
     * fake holds just the join rows and has no view of the projects table, so it
     * applies the insert — the ownership contract is exercised against real
     * SQLite in the repository sync tests instead.
     */
    override suspend fun insertForUser(
        projectId: String,
        tagGroupId: String,
        userId: String,
    ) {
        store.update { list ->
            if (list.any { it.projectId == projectId && it.tagGroupId == tagGroupId }) {
                list
            } else {
                list + ProjectInheritedTagGroupCrossRef(projectId = projectId, tagGroupId = tagGroupId)
            }
        }
    }

    /** No projects table in this fake, so ownership cannot be evaluated. */
    override suspend fun isProjectOwnedBy(
        projectId: String,
        userId: String,
    ): Boolean = true

    /**
     * Mirrors the real DAO minus the `projects.user_id` sub-select — this fake holds
     * only the join rows, so a group id is removed from every project that has it.
     */
    override suspend fun deleteByGroupForUser(
        tagGroupId: String,
        userId: String,
    ): Int {
        val before = store.value.count { it.tagGroupId == tagGroupId }
        store.update { list -> list.filter { it.tagGroupId != tagGroupId } }
        return before
    }

    override suspend fun listAllForUser(userId: String): List<ProjectInheritedTagGroupCrossRef> = store.value

    /**
     * Scoped the way the real DAO scopes it: through the owning project's
     * `user_id`, because the join table itself carries no owner column.
     */
    override suspend fun deleteAllForUserProjects(userId: String): Int {
        val owned =
            projects.value.values
                .filter { it.userId == userId }
                .map { it.id }
                .toSet()
        val before = store.value.count { it.projectId in owned }
        store.update { list -> list.filterNot { it.projectId in owned } }
        return before
    }

    override suspend fun insert(ref: ProjectInheritedTagGroupCrossRef) {
        store.update { list ->
            if (list.any { it.projectId == ref.projectId && it.tagGroupId == ref.tagGroupId }) {
                list
            } else {
                list + ref
            }
        }
    }

    /**
     * One inheritance row: the link between a project and a tag group.
     *
     * The real DAO scopes this through the owning project's `user_id`; this fake
     * holds only the join rows and has no view of the projects table, so it
     * removes the pair it is given.
     */
    override suspend fun delete(
        projectId: String,
        tagGroupId: String,
        userId: String,
    ): Int {
        val before = store.value.count { it.projectId == projectId && it.tagGroupId == tagGroupId }
        store.update { list ->
            list.filterNot { it.projectId == projectId && it.tagGroupId == tagGroupId }
        }
        return before
    }
}

private class FakeTimeEntryDao(private val store: MutableStateFlow<Map<String, TimeEntryEntity>>) : TimeEntryDao {
    override fun watchForTask(taskId: String): Flow<List<TimeEntryEntity>> =
        store.map { map ->
            map.values.filter { it.taskId == taskId && it.deletedAt == null }.sortedByDescending { it.startedAt }
        }

    override fun watchOpenEntry(userId: String): Flow<TimeEntryEntity?> =
        store.map { map -> map.values.find { it.userId == userId && it.endedAt == null && it.deletedAt == null } }

    override suspend fun getOpenEntry(userId: String): TimeEntryEntity? =
        store.value.values.find { it.userId == userId && it.endedAt == null && it.deletedAt == null }

    override suspend fun getByIdForUser(
        id: String,
        userId: String,
    ): TimeEntryEntity? = store.value[id]?.takeIf { it.userId == userId }

    override fun watchForUserInRange(
        userId: String,
        startMs: Long,
        endMs: Long,
    ): Flow<List<TimeEntryEntity>> =
        store.map { map ->
            map.values
                .filter {
                    it.userId == userId &&
                        it.startedAt >= startMs &&
                        it.startedAt < endMs &&
                        it.deletedAt == null
                }.sortedByDescending { it.startedAt }
        }

    override suspend fun upsert(entity: TimeEntryEntity) {
        store.update { map -> map + (entity.id to entity) }
    }

    override suspend fun stopEntry(
        id: String,
        endedAt: Long,
        updatedAt: Long,
        userId: String,
    ): Int {
        val before = store.value[id]
        if (before == null || before.userId != userId) return 0
        store.update { map -> map + (id to before.copy(endedAt = endedAt, updatedAt = updatedAt)) }
        return 1
    }

    override suspend fun updateNote(
        id: String,
        note: String?,
        updatedAt: Long,
        userId: String,
    ): Int {
        val before = store.value[id] ?: return 0
        if (before.userId != userId) return 0
        store.update { map -> map + (id to before.copy(note = note, updatedAt = updatedAt)) }
        return 1
    }

    override suspend fun softDelete(
        id: String,
        deletedAt: Long,
        userId: String,
    ): Int {
        val before = store.value[id] ?: return 0
        if (before.userId != userId) return 0
        store.update { map -> map + (id to before.copy(deletedAt = deletedAt, updatedAt = deletedAt)) }
        return 1
    }

    override suspend fun delete(
        id: String,
        userId: String,
    ): Int {
        val before = store.value[id] ?: return 0
        if (before.userId != userId) return 0
        store.update { map -> map - id }
        return 1
    }

    override suspend fun listAllForUser(userId: String): List<TimeEntryEntity> =
        store.value.values.filter { it.userId == userId }

    /**
     * The profile wipe reaches every row the profile owns, trashed ones included.
     */
    override suspend fun deleteAllForUser(userId: String): Int {
        val doomed = store.value.values.filter { it.userId == userId }
        store.update { map -> map.filterValues { it.userId != userId } }
        return doomed.size
    }
}

/**
 * The statuses that mean the user has already answered.
 *
 * The same three the domain knows: a change in one of them is decided, and a
 * proposal whose changes are all decided is not waiting for anything.
 */
private val DECIDED_STATUSES = setOf("Confirmed", "Rejected", "Retracted")

/**
 * In-memory [ProposalDao].
 *
 * The compare-and-set in [claimItem] is reproduced faithfully — it is the property
 * under test in `ApplyProposalItemUseCaseTest` (a second tap must apply nothing), so
 * a fake that always returned 1 would make that test lie.
 */
private class FakeProposalDao(
    private val proposals: MutableStateFlow<Map<String, AiProposalEntity>>,
    private val items: MutableStateFlow<Map<String, ProposalItemEntity>>,
) : ProposalDao {
    override suspend fun upsertProposal(entity: AiProposalEntity) {
        proposals.update { it + (entity.id to entity) }
    }

    override suspend fun getProposal(id: String): AiProposalEntity? = proposals.value[id]

    override fun watchProposal(id: String): Flow<AiProposalEntity?> = proposals.map { it[id] }

    override fun watchProposalsForTarget(
        targetId: String,
        targetKind: String,
        userId: String,
    ): Flow<List<AiProposalEntity>> =
        proposals.map { map ->
            map.values
                .filter {
                    it.targetId == targetId &&
                        it.targetKind == targetKind &&
                        it.userId == userId
                }.sortedByDescending { it.createdAt }
        }

    /**
     * The proposals that still wait for a decision.
     *
     * The rule is the domain's: a change that has not been decided keeps the
     * proposal waiting. The rows are the same ones the real query asks for — the
     * waiting ones and not every proposal the user ever made.
     */
    override fun watchWaitingProposals(userId: String): Flow<List<AiProposalEntity>> =
        combine(proposals, items) { rows, allItems ->
            rows.values
                .filter { row ->
                    row.userId == userId &&
                        allItems.values.any {
                            it.proposalId == row.id && it.status !in DECIDED_STATUSES
                        }
                }.sortedByDescending { it.createdAt }
        }

    override suspend fun updateProposalStatus(
        id: String,
        status: String,
        updatedAt: Long,
        userId: String,
    ): Int {
        val before = proposals.value[id] ?: return 0
        if (before.userId != userId) return 0
        proposals.update { it + (id to before.copy(status = status, updatedAt = updatedAt)) }
        return 1
    }

    /**
     * The profile wipe reaches every proposal of the profile.
     */
    override suspend fun deleteAllForUser(userId: String): Int {
        val doomed = proposals.value.values.filter { it.userId == userId }
        proposals.update { map -> map.filterValues { it.userId != userId } }
        return doomed.size
    }
}

/**
 * In-memory [ProposalItemDao].
 *
 * The compare-and-set in [claimItem] is reproduced faithfully — it is the property
 * under test in `ApplyProposalItemUseCaseTest` (a second tap must apply nothing), so
 * a fake that always returned 1 would make that test lie. The ownership check is
 * likewise real: a fake that skipped it would hide a cross-user decision.
 */
private class FakeProposalItemDao(
    private val proposals: MutableStateFlow<Map<String, AiProposalEntity>>,
    private val items: MutableStateFlow<Map<String, ProposalItemEntity>>,
) : ProposalItemDao {
    override suspend fun upsertItem(entity: ProposalItemEntity) {
        items.update { it + (entity.id to entity) }
    }

    override suspend fun getItem(id: String): ProposalItemEntity? = items.value[id]

    override fun watchItemsForProposal(proposalId: String): Flow<List<ProposalItemEntity>> =
        items.map { map -> map.values.filter { it.proposalId == proposalId }.sortedBy { it.sortOrder } }

    override suspend fun getItemsForProposal(proposalId: String): List<ProposalItemEntity> =
        items.value.values
            .filter { it.proposalId == proposalId }
            .sortedBy { it.sortOrder }

    override suspend fun countItemsWithFingerprint(
        proposalId: String,
        fingerprint: String,
    ): Int = items.value.values.count { it.proposalId == proposalId && it.fingerprint == fingerprint }

    override suspend fun claimItem(
        userId: String,
        id: String,
        status: String,
        expectedStatus: String,
        decidedAt: Long,
        actor: String,
        reason: String?,
    ): Int {
        val before = items.value[id] ?: return 0
        // The whole point: only a row in the status the caller expects can transition.
        // The expected status is not always "Pending" — a turn-down has to reach a
        // change whose status this build cannot read.
        if (before.status != expectedStatus) return 0
        if (proposals.value[before.proposalId]?.userId != userId) return 0
        items.update { map ->
            map + (
                id to
                    before.copy(
                        status = status,
                        decidedAt = decidedAt,
                        decidedActor = actor,
                        rejectionReason = reason,
                    )
            )
        }
        return 1
    }

    /**
     * The mirror of the claim: a confirmed item goes back to `Pending`.
     *
     * The guard is the same shape as the claim's — the row must be confirmed, and
     * confirmed by the actor that is releasing it — because a fake that released any
     * confirmed row would let a second user undo a decision that was not theirs.
     */
    override suspend fun releaseClaim(
        userId: String,
        id: String,
        actor: String,
    ): Int {
        val before = items.value[id]
        val releasable =
            before != null &&
                before.status == "Confirmed" &&
                before.decidedActor == actor &&
                proposals.value[before.proposalId]?.userId == userId
        if (before == null || !releasable) return 0
        items.update { map ->
            map + (
                id to
                    before.copy(
                        status = "Pending",
                        decidedAt = null,
                        decidedActor = null,
                        rejectionReason = null,
                    )
            )
        }
        return 1
    }

    override suspend fun retractPendingItems(
        proposalId: String,
        userId: String,
    ): Int {
        val owned = proposals.value[proposalId]?.userId == userId
        val affected =
            if (owned) {
                items.value.values.filter {
                    it.proposalId == proposalId && it.status !in DECIDED_STATUSES
                }
            } else {
                emptyList()
            }
        if (affected.isEmpty()) return 0
        items.update { map ->
            map.mapValues { (key, value) ->
                if (affected.any { it.id == key }) value.copy(status = "Retracted") else value
            }
        }
        return affected.size
    }

    /**
     * Rewrites a pending item, with the same guard the claim uses.
     *
     * Only a pending item of the user's own proposal can be rewritten — a decided
     * item is a decision, and rewriting it would rewrite what the user decided.
     */
    override suspend fun updatePendingItem(
        userId: String,
        id: String,
        kindJson: String,
        humanSummary: String,
        fingerprint: String,
    ): Int {
        val before = items.value[id] ?: return 0
        if (before.status != "Pending") return 0
        if (proposals.value[before.proposalId]?.userId != userId) return 0
        items.update { map ->
            map + (
                id to
                    before.copy(
                        kindJson = kindJson,
                        humanSummary = humanSummary,
                        fingerprint = fingerprint,
                    )
            )
        }
        return 1
    }

    override suspend fun rejectedFingerprints(
        userId: String,
        limit: Int,
    ): List<String> {
        val ownerIds =
            proposals.value.values
                .filter { it.userId == userId }
                .map { it.id }
                .toSet()
        return items.value.values
            .filter { it.proposalId in ownerIds && it.status == "Rejected" }
            .sortedByDescending { it.decidedAt ?: 0L }
            .take(limit)
            .map { it.fingerprint }
    }

    /**
     * The profile wipe reaches every item of the profile's proposals. The items
     * carry no owner column, so ownership comes from the parent proposal — the
     * same subquery the real statement uses.
     */
    override suspend fun deleteAllForUser(userId: String): Int {
        val ownerIds =
            proposals.value.values
                .filter { it.userId == userId }
                .map { it.id }
                .toSet()
        val doomed = items.value.values.filter { it.proposalId in ownerIds }
        items.update { map -> map.filterValues { it.proposalId !in ownerIds } }
        return doomed.size
    }
}

// ─── OwnerScopeDao ─────────────────────────────────────────────────────────────

/**
 * In-memory [OwnerScopeDao] — the parent id sets REQ-UA-017 scopes its erase by.
 *
 * Split from [FakeOwnerEraseDao] because it is a split in the real contract too: these
 * are reads, those are writes, and the whole reason the caller holds these ids before
 * it deletes anything is that a delete cannot find the children that named a parent
 * once that parent is gone.
 */
private class FakeOwnerScopeDao(
    private val tasks: MutableStateFlow<Map<String, TaskEntity>>,
    private val projects: MutableStateFlow<Map<String, ProjectEntity>>,
    private val notes: MutableStateFlow<Map<String, NoteEntity>>,
) : OwnerScopeDao {
    override suspend fun listTaskIdsForOwner(scopedUserIds: List<String>): List<String> =
        tasks.value.values
            .filter { it.userId in scopedUserIds }
            .map { it.id }

    override suspend fun listProjectIdsForOwner(scopedUserIds: List<String>): List<String> =
        projects.value.values
            .filter { it.userId in scopedUserIds }
            .map { it.id }

    override suspend fun countTasks(scopedUserIds: List<String>): Int =
        tasks.value.values.count { it.userId in scopedUserIds }

    override suspend fun countNotes(scopedUserIds: List<String>): Int =
        notes.value.values.count { it.userId in scopedUserIds }
}

// ─── OwnerEraseDao ─────────────────────────────────────────────────────────────

/**
 * The in-memory twin of `OwnerReassignDao`.
 *
 * Every statement is an exact `(from, to)` equality match, exactly like the SQL. A fake
 * that matched by prefix or suffix would hide the very defect the DAO is shaped to
 * prevent — handing one account's rows to another — so there is deliberately no pattern
 * logic here either. Each method is spelled out rather than sharing a generic helper,
 * for the same reason the SQL has one statement per table: the shape of the statement is
 * the thing under test.
 */
private class FakeOwnerReassignDao(
    /** Thrown before the first statement runs; see `FakeAppDatabase.failReassign`. */
    private val failWith: () -> Unit,
    private val tasks: MutableStateFlow<Map<String, TaskEntity>>,
    private val projects: MutableStateFlow<Map<String, ProjectEntity>>,
    private val notes: MutableStateFlow<Map<String, NoteEntity>>,
    private val tags: MutableStateFlow<Map<String, TagEntity>>,
    private val tagGroups: MutableStateFlow<Map<String, TagGroupEntity>>,
    private val taskReminders: MutableStateFlow<Map<Pair<String, String>, TaskReminderEntity>>,
    private val projectReminders: MutableStateFlow<Map<Pair<String, String>, ProjectReminderEntity>>,
    private val timeEntries: MutableStateFlow<Map<String, TimeEntryEntity>>,
    private val agendaViews: MutableStateFlow<Map<String, AgendaViewEntity>>,
    private val chatConversations: MutableStateFlow<Map<String, ChatConversationEntity>>,
    private val chatMessages: MutableStateFlow<Map<String, ChatMessageEntity>>,
    private val profiles: MutableStateFlow<Map<String, ProfileEntity>>,
    private val outbox: MutableStateFlow<Map<String, SyncOutboxEntity>>,
    private val deadLetter: MutableStateFlow<Map<String, SyncDeadLetterEntity>>,
    private val shadow: MutableStateFlow<Map<SyncShadowKey, SyncShadowEntity>>,
) : OwnerReassignDao {
    // ── Data rows: exact equality on the composed scope ───────────────────────

    override suspend fun reassignTasks(
        from: String,
        to: String,
    ): Int {
        failWith()
        val doomed = tasks.value.values.count { it.userId == from }
        tasks.update { current -> current.mapValues { (_, t) -> if (t.userId == from) t.copy(userId = to) else t } }
        return doomed
    }

    override suspend fun reassignNotes(
        from: String,
        to: String,
    ): Int {
        val doomed = notes.value.values.count { it.userId == from }
        notes.update { current -> current.mapValues { (_, n) -> if (n.userId == from) n.copy(userId = to) else n } }
        return doomed
    }

    override suspend fun reassignProjects(
        from: String,
        to: String,
    ): Int {
        val doomed = projects.value.values.count { it.userId == from }
        projects.update { current -> current.mapValues { (_, p) -> if (p.userId == from) p.copy(userId = to) else p } }
        return doomed
    }

    override suspend fun reassignTags(
        from: String,
        to: String,
    ): Int {
        val doomed = tags.value.values.count { it.userId == from }
        tags.update { current -> current.mapValues { (_, t) -> if (t.userId == from) t.copy(userId = to) else t } }
        return doomed
    }

    override suspend fun reassignTagGroups(
        from: String,
        to: String,
    ): Int {
        val doomed = tagGroups.value.values.count { it.userId == from }
        tagGroups.update { current -> current.mapValues { (_, g) -> if (g.userId == from) g.copy(userId = to) else g } }
        return doomed
    }

    override suspend fun reassignTaskReminders(
        from: String,
        to: String,
    ): Int {
        val doomed = taskReminders.value.values.count { it.userId == from }
        taskReminders.update { current ->
            current.mapValues { (_, r) ->
                if (r.userId == from) {
                    r.copy(userId = to)
                } else {
                    r
                }
            }
        }
        return doomed
    }

    override suspend fun reassignProjectReminders(
        from: String,
        to: String,
    ): Int {
        val doomed = projectReminders.value.values.count { it.userId == from }
        projectReminders.update { current ->
            current.mapValues { (_, r) ->
                if (r.userId == from) {
                    r.copy(userId = to)
                } else {
                    r
                }
            }
        }
        return doomed
    }

    override suspend fun reassignTimeEntries(
        from: String,
        to: String,
    ): Int {
        val doomed = timeEntries.value.values.count { it.userId == from }
        timeEntries.update { current ->
            current.mapValues { (_, e) ->
                if (e.userId == from) e.copy(userId = to) else e
            }
        }
        return doomed
    }

    override suspend fun reassignAgendaViews(
        from: String,
        to: String,
    ): Int {
        val doomed = agendaViews.value.values.count { it.userId == from }
        agendaViews.update { current ->
            current.mapValues { (_, v) ->
                if (v.userId == from) v.copy(userId = to) else v
            }
        }
        return doomed
    }

    override suspend fun reassignChatConversations(
        from: String,
        to: String,
    ): Int {
        val doomed = chatConversations.value.values.count { it.userId == from }
        chatConversations.update { current ->
            current.mapValues { (_, c) -> if (c.userId == from) c.copy(userId = to) else c }
        }
        return doomed
    }

    override suspend fun reassignChatMessages(
        from: String,
        to: String,
    ): Int {
        val doomed = chatMessages.value.values.count { it.userId == from }
        chatMessages.update { current ->
            current.mapValues { (_, m) -> if (m.userId == from) m.copy(userId = to) else m }
        }
        return doomed
    }

    // ── Ownership and sync state: exact equality on the bare owner ───────────

    override suspend fun reassignProfiles(
        fromOwnerId: String,
        toOwnerId: String,
    ): Int {
        val doomed = profiles.value.values.count { it.userId == fromOwnerId }
        profiles.update { current ->
            current.mapValues { (_, profile) ->
                if (profile.userId == fromOwnerId) profile.copy(userId = toOwnerId) else profile
            }
        }
        return doomed
    }

    override suspend fun reassignOutbox(
        fromOwnerId: String,
        toOwnerId: String,
    ): Int {
        val doomed = outbox.value.values.count { it.ownerId == fromOwnerId }
        outbox.update { current ->
            current.mapValues { (_, patch) ->
                if (patch.ownerId == fromOwnerId) patch.copy(ownerId = toOwnerId) else patch
            }
        }
        return doomed
    }

    override suspend fun reassignDeadLetter(
        fromOwnerId: String,
        toOwnerId: String,
    ): Int {
        val doomed = deadLetter.value.values.count { it.ownerId == fromOwnerId }
        deadLetter.update { current ->
            current.mapValues { (_, patch) ->
                if (patch.ownerId == fromOwnerId) patch.copy(ownerId = toOwnerId) else patch
            }
        }
        return doomed
    }

    override suspend fun reassignShadows(
        fromOwnerId: String,
        toOwnerId: String,
    ): Int {
        val doomed = shadow.value.values.count { it.ownerId == fromOwnerId }
        shadow.update { current ->
            current.mapValues { (_, row) ->
                if (row.ownerId == fromOwnerId) row.copy(ownerId = toOwnerId) else row
            }
        }
        return doomed
    }

    // ── Preview (count without reassign) ───────────────────────────────────────

    override suspend fun countTasks(scopedUserIds: List<String>): Int =
        tasks.value.values.count { it.userId in scopedUserIds }

    override suspend fun countNotes(scopedUserIds: List<String>): Int =
        notes.value.values.count { it.userId in scopedUserIds }

    override suspend fun countProjects(scopedUserIds: List<String>): Int =
        projects.value.values.count { it.userId in scopedUserIds }

    override suspend fun countTags(scopedUserIds: List<String>): Int =
        tags.value.values.count { it.userId in scopedUserIds }

    override suspend fun countTagGroups(scopedUserIds: List<String>): Int =
        tagGroups.value.values.count { it.userId in scopedUserIds }

    override suspend fun countTaskReminders(scopedUserIds: List<String>): Int =
        taskReminders.value.values.count { it.userId in scopedUserIds }

    override suspend fun countProjectReminders(scopedUserIds: List<String>): Int =
        projectReminders.value.values.count { it.userId in scopedUserIds }

    override suspend fun countTimeEntries(scopedUserIds: List<String>): Int =
        timeEntries.value.values.count { it.userId in scopedUserIds }

    override suspend fun countAgendaViews(scopedUserIds: List<String>): Int =
        agendaViews.value.values.count { it.userId in scopedUserIds }

    override suspend fun countChatConversations(scopedUserIds: List<String>): Int =
        chatConversations.value.values.count { it.userId in scopedUserIds }

    override suspend fun countChatMessages(scopedUserIds: List<String>): Int =
        chatMessages.value.values.count { it.userId in scopedUserIds }

    override suspend fun countProfiles(ownerId: String): Int = profiles.value.values.count { it.userId == ownerId }

    override suspend fun countOutbox(ownerId: String): Int = outbox.value.values.count { it.ownerId == ownerId }

    override suspend fun countDeadLetter(ownerId: String): Int = deadLetter.value.values.count { it.ownerId == ownerId }

    override suspend fun countShadows(ownerId: String): Int = shadow.value.values.count { it.ownerId == ownerId }
}

/**
 * In-memory [OwnerEraseDao] — every owner-scoped delete REQ-UA-017 performs.
 *
 * It lives in one fake class for the same reason it lives in one real DAO: the four
 * child tables carry no `user_id`, so their deletes are only correct when the parent
 * id sets — read from [FakeOwnerScopeDao] first — still resolve against live parents,
 * and the caller is the thing that decides that order.
 *
 * Every sub-select is read from the **live** parent store at call time, never from a
 * captured list — `OwnerScopedEraser` passes the ids it read moments earlier, and a
 * fake that trusted that list would keep passing after the real query stopped
 * selecting through `tasks`/`projects`.
 */
private class FakeOwnerEraseDao(
    private val tasks: MutableStateFlow<Map<String, TaskEntity>>,
    private val taskTags: MutableStateFlow<List<TaskTagCrossRef>>,
    private val taskDependencies: MutableStateFlow<List<TaskDependencyCrossRef>>,
    private val checklist: MutableStateFlow<Map<String, ChecklistItemEntity>>,
    private val projects: MutableStateFlow<Map<String, ProjectEntity>>,
    private val projectTagGroups: MutableStateFlow<List<ProjectInheritedTagGroupCrossRef>>,
    private val notes: MutableStateFlow<Map<String, NoteEntity>>,
    private val tags: MutableStateFlow<Map<String, TagEntity>>,
    private val tagGroups: MutableStateFlow<Map<String, TagGroupEntity>>,
    private val taskReminders: MutableStateFlow<Map<Pair<String, String>, TaskReminderEntity>>,
    private val projectReminders: MutableStateFlow<Map<Pair<String, String>, ProjectReminderEntity>>,
    private val timeEntries: MutableStateFlow<Map<String, TimeEntryEntity>>,
    private val agendaViews: MutableStateFlow<Map<String, AgendaViewEntity>>,
    private val chatConversations: MutableStateFlow<Map<String, ChatConversationEntity>>,
    private val chatMessages: MutableStateFlow<Map<String, ChatMessageEntity>>,
    private val profiles: MutableStateFlow<Map<String, ProfileEntity>>,
) : OwnerEraseDao {
    // ── Children: scoped through their parent, at call time ───────────────────

    /**
     * The `{ id IN taskIds AND user_id IN scopedUserIds }` sub-select the three
     * task-scoped child deletes share, resolved against the store as it is now.
     */
    private fun parentTaskIds(
        taskIds: List<String>,
        scopedUserIds: List<String>,
    ): Set<String> =
        tasks.value.values
            .filter { it.id in taskIds && it.userId in scopedUserIds }
            .mapTo(mutableSetOf()) { it.id }

    override suspend fun deleteTagRefs(
        taskIds: List<String>,
        scopedUserIds: List<String>,
    ): Int {
        val parents = parentTaskIds(taskIds, scopedUserIds)
        val doomed = taskTags.value.filter { it.taskId in parents }
        taskTags.update { refs -> refs.filterNot { it.taskId in parents } }
        return doomed.size
    }

    /** Both directions: a surviving task must not keep pointing at a deleted one. */
    override suspend fun deleteDependencies(
        taskIds: List<String>,
        scopedUserIds: List<String>,
    ): Int {
        val parents = parentTaskIds(taskIds, scopedUserIds)
        val doomed = taskDependencies.value.filter { it.taskId in parents || it.dependsOnTaskId in parents }
        taskDependencies.update { refs ->
            refs.filterNot { it.taskId in parents || it.dependsOnTaskId in parents }
        }
        return doomed.size
    }

    override suspend fun deleteChecklistItems(
        taskIds: List<String>,
        scopedUserIds: List<String>,
    ): Int {
        val parents = parentTaskIds(taskIds, scopedUserIds)
        val doomed = checklist.value.values.filter { it.taskId in parents }
        checklist.update { current -> current.filterValues { it.taskId !in parents } }
        return doomed.size
    }

    /** Scoped through `projects`, not `tasks` — the same parent the real query names. */
    override suspend fun deleteInheritedTagGroups(
        projectIds: List<String>,
        scopedUserIds: List<String>,
    ): Int {
        val parents =
            projects.value.values
                .filter { it.id in projectIds && it.userId in scopedUserIds }
                .mapTo(mutableSetOf()) { it.id }
        val doomed = projectTagGroups.value.filter { it.projectId in parents }
        projectTagGroups.update { list -> list.filterNot { it.projectId in parents } }
        return doomed.size
    }

    // ── Parents: straight membership on `user_id` ─────────────────────────────

    override suspend fun deleteTasks(scopedUserIds: List<String>): Int {
        val doomed =
            tasks.value.values
                .filter { it.userId in scopedUserIds }
                .map { it.id }
        tasks.update { current -> current - doomed.toSet() }
        return doomed.size
    }

    override suspend fun deleteNotes(scopedUserIds: List<String>): Int {
        val doomed =
            notes.value.values
                .filter { it.userId in scopedUserIds }
                .map { it.id }
        notes.update { current -> current - doomed.toSet() }
        return doomed.size
    }

    override suspend fun deleteProjects(scopedUserIds: List<String>): Int {
        val doomed =
            projects.value.values
                .filter { it.userId in scopedUserIds }
                .map { it.id }
        projects.update { current -> current - doomed.toSet() }
        return doomed.size
    }

    override suspend fun deleteTags(scopedUserIds: List<String>): Int {
        val doomed =
            tags.value.values
                .filter { it.userId in scopedUserIds }
                .map { it.id }
        tags.update { current -> current - doomed.toSet() }
        return doomed.size
    }

    override suspend fun deleteTagGroups(scopedUserIds: List<String>): Int {
        val doomed =
            tagGroups.value.values
                .filter { it.userId in scopedUserIds }
                .map { it.id }
        tagGroups.update { current -> current - doomed.toSet() }
        return doomed.size
    }

    override suspend fun deleteTaskReminders(scopedUserIds: List<String>): Int {
        val doomed = taskReminders.value.values.filter { it.userId in scopedUserIds }
        taskReminders.update { current -> current.filterValues { it.userId !in scopedUserIds } }
        return doomed.size
    }

    override suspend fun deleteProjectReminders(scopedUserIds: List<String>): Int {
        val doomed = projectReminders.value.values.filter { it.userId in scopedUserIds }
        projectReminders.update { current -> current.filterValues { it.userId !in scopedUserIds } }
        return doomed.size
    }

    override suspend fun deleteTimeEntries(scopedUserIds: List<String>): Int {
        val doomed =
            timeEntries.value.values
                .filter { it.userId in scopedUserIds }
                .map { it.id }
        timeEntries.update { current -> current - doomed.toSet() }
        return doomed.size
    }

    override suspend fun deleteAgendaViews(scopedUserIds: List<String>): Int {
        val doomed =
            agendaViews.value.values
                .filter { it.userId in scopedUserIds }
                .map { it.id }
        agendaViews.update { current -> current - doomed.toSet() }
        return doomed.size
    }

    override suspend fun deleteChatMessages(scopedUserIds: List<String>): Int {
        val doomed =
            chatMessages.value.values
                .filter { it.userId in scopedUserIds }
                .map { it.id }
        chatMessages.update { current -> current - doomed.toSet() }
        return doomed.size
    }

    override suspend fun deleteChatConversations(scopedUserIds: List<String>): Int {
        val doomed =
            chatConversations.value.values
                .filter { it.userId in scopedUserIds }
                .map { it.id }
        chatConversations.update { current -> current - doomed.toSet() }
        return doomed.size
    }

    // ── Preview (count without delete) ────────────────────────────────────────

    override suspend fun countTagRefs(
        taskIds: List<String>,
        scopedUserIds: List<String>,
    ): Int {
        val parents = parentTaskIds(taskIds, scopedUserIds)
        return taskTags.value.count { it.taskId in parents }
    }

    override suspend fun countDependencies(
        taskIds: List<String>,
        scopedUserIds: List<String>,
    ): Int {
        val parents = parentTaskIds(taskIds, scopedUserIds)
        return taskDependencies.value.count { it.taskId in parents || it.dependsOnTaskId in parents }
    }

    override suspend fun countChecklistItems(
        taskIds: List<String>,
        scopedUserIds: List<String>,
    ): Int {
        val parents = parentTaskIds(taskIds, scopedUserIds)
        return checklist.value.values.count { it.taskId in parents }
    }

    override suspend fun countInheritedTagGroups(
        projectIds: List<String>,
        scopedUserIds: List<String>,
    ): Int {
        val parents =
            projects.value.values
                .filter { it.id in projectIds && it.userId in scopedUserIds }
                .mapTo(mutableSetOf()) { it.id }
        return projectTagGroups.value.count { it.projectId in parents }
    }

    override suspend fun countTasks(scopedUserIds: List<String>): Int =
        tasks.value.values.count { it.userId in scopedUserIds }

    override suspend fun countNotes(scopedUserIds: List<String>): Int =
        notes.value.values.count { it.userId in scopedUserIds }

    override suspend fun countProjects(scopedUserIds: List<String>): Int =
        projects.value.values.count { it.userId in scopedUserIds }

    override suspend fun countTags(scopedUserIds: List<String>): Int =
        tags.value.values.count { it.userId in scopedUserIds }

    override suspend fun countTagGroups(scopedUserIds: List<String>): Int =
        tagGroups.value.values.count { it.userId in scopedUserIds }

    override suspend fun countTaskReminders(scopedUserIds: List<String>): Int =
        taskReminders.value.values.count { it.userId in scopedUserIds }

    override suspend fun countProjectReminders(scopedUserIds: List<String>): Int =
        projectReminders.value.values.count { it.userId in scopedUserIds }

    override suspend fun countTimeEntries(scopedUserIds: List<String>): Int =
        timeEntries.value.values.count { it.userId in scopedUserIds }

    override suspend fun countAgendaViews(scopedUserIds: List<String>): Int =
        agendaViews.value.values.count { it.userId in scopedUserIds }

    override suspend fun countChatConversations(scopedUserIds: List<String>): Int =
        chatConversations.value.values.count { it.userId in scopedUserIds }

    override suspend fun countChatMessages(scopedUserIds: List<String>): Int =
        chatMessages.value.values.count { it.userId in scopedUserIds }

    override suspend fun countProfiles(ownerId: String): Int = profiles.value.values.count { it.userId == ownerId }
}

/**
 * The links held by a JSON-array column (`outgoing_links`), decoded.
 *
 * A value that is not a JSON array has no links — the same answer the SQL gives, where
 * `json_each` over an unparsable value is skipped instead of failing the whole query.
 */
private fun storedLinks(json: String): List<String> =
    runCatching { Json.decodeFromString(ListSerializer(String.serializer()), json) }.getOrDefault(emptyList())

/**
 * The cross-reference reads that name a **selector** rather than a list of task ids.
 *
 * Split out of [FakeTaskDao] so the dao stays under detekt's size limit, and because they
 * are one idea: the tasks behind a parent or a series, scoped to their owner, and the edges
 * that belong to those tasks. The SQL does the same thing with a subquery.
 */
private class FakeSelectorCrossRefs(
    private val store: MutableStateFlow<Map<String, TaskEntity>>,
    private val crossRefs: MutableStateFlow<List<TaskTagCrossRef>>,
    private val depRefs: MutableStateFlow<List<TaskDependencyCrossRef>>,
) {
    fun tagRefsOfSubtasks(
        parentId: String,
        userId: String,
    ): Flow<List<TaskTagCrossRef>> =
        behindSelector(crossRefs, userId) {
            it.parentTaskId == parentId &&
                it.archivedAt == null
        }

    fun dependencyRefsOfSubtasks(
        parentId: String,
        userId: String,
    ): Flow<List<TaskDependencyCrossRef>> =
        behindSelector(depRefs, userId) {
            it.parentTaskId == parentId &&
                it.archivedAt == null
        }

    fun tagRefsOfSeries(
        seriesId: String,
        userId: String,
    ): Flow<List<TaskTagCrossRef>> = behindSelector(crossRefs, userId) { it.seriesId == seriesId }

    fun dependencyRefsOfSeries(
        seriesId: String,
        userId: String,
    ): Flow<List<TaskDependencyCrossRef>> = behindSelector(depRefs, userId) { it.seriesId == seriesId }

    private fun <T> behindSelector(
        refs: MutableStateFlow<List<T>>,
        userId: String,
        selector: (TaskEntity) -> Boolean,
    ): Flow<List<T>> =
        combine(refs, store) { rows, tasks ->
            val behind =
                tasks.values
                    .filter { it.userId == userId && selector(it) }
                    .map { it.id }
                    .toSet()
            rows.filter { ref ->
                when (ref) {
                    is TaskTagCrossRef -> ref.taskId in behind
                    is TaskDependencyCrossRef -> ref.taskId in behind
                    else -> false
                }
            }
        }
}

private class FakeChatConversationDao(
    private val store: MutableStateFlow<Map<String, ChatConversationEntity>>,
    private val messages: MutableStateFlow<Map<String, ChatMessageEntity>>,
    private val owner: FakeAppDatabase,
) : ChatConversationDao {
    override suspend fun upsertConversation(entity: ChatConversationEntity) {
        store.update { it + (entity.id to entity) }
    }

    override fun observeLatestForUser(userId: String): Flow<ChatConversationEntity?> =
        store.map { map ->
            map.values
                .filter { it.userId == userId }
                .maxWithOrNull(
                    compareBy<ChatConversationEntity> { it.updatedAt }.thenBy { it.createdAt }.thenBy { it.id },
                )
        }

    override suspend fun getByIdForUser(
        id: String,
        userId: String,
    ): ChatConversationEntity? = store.value[id]?.takeIf { it.userId == userId }

    override suspend fun ownerOfConversation(id: String): String? = store.value[id]?.userId

    override fun observeConversationOwners(): Flow<List<ChatOwnerRow>> =
        store.map { rows -> rows.values.sortedBy { it.id }.map { ChatOwnerRow(id = it.id, userId = it.userId) } }

    override suspend fun ownersOfConversations(ids: List<String>): List<ChatOwnerRow> =
        ids.distinct().mapNotNull { id -> store.value[id]?.let { ChatOwnerRow(id = it.id, userId = it.userId) } }

    override suspend fun updateForUser(
        id: String,
        userId: String,
        createdAt: Long,
        updatedAt: Long,
    ): Int {
        val current = store.value[id] ?: return 0
        if (current.userId != userId) return 0
        store.update { it + (id to current.copy(createdAt = createdAt, updatedAt = updatedAt)) }
        return 1
    }

    override suspend fun insertIfAbsent(entity: ChatConversationEntity): Long {
        var inserted = false
        store.update { current ->
            if (current.containsKey(entity.id)) {
                current
            } else {
                inserted = true
                current + (entity.id to entity)
            }
        }
        return if (inserted) 1L else -1L
    }

    override suspend fun listAllForUser(userId: String): List<ChatConversationEntity> {
        owner.chatReads += "chat_conversations" to owner.insideReadSnapshot
        return store.value.values
            .filter { it.userId == userId }
            .sortedWith(compareByDescending<ChatConversationEntity> { it.updatedAt }.thenByDescending { it.createdAt })
    }

    override suspend fun touchForUser(
        id: String,
        userId: String,
        updatedAt: Long,
    ): Int {
        val current = store.value[id] ?: return 0
        if (current.userId != userId) return 0
        store.update { it + (id to current.copy(updatedAt = updatedAt)) }
        return 1
    }

    override suspend fun deleteAllForUser(userId: String): Int {
        val doomed =
            store.value.values
                .filter { it.userId == userId }
                .map { it.id }
        store.update { current -> current - doomed.toSet() }
        return doomed.size
    }

    /** Takes one conversation out, under the profile that owns it. */
    override suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int {
        val current = store.value[id] ?: return 0
        if (current.userId != userId) return 0
        store.update { it - id }
        return 1
    }

    override suspend fun ownerOfForeignMessageInConversation(
        conversationId: String,
        userId: String,
    ): String? =
        messages.value.values
            .firstOrNull { it.conversationId == conversationId && it.userId != userId }
            ?.userId
}

private class FakeChatMessageDao(
    private val store: MutableStateFlow<Map<String, ChatMessageEntity>>,
    private val owner: FakeAppDatabase,
) : ChatMessageDao {
    override suspend fun insertMessage(entity: ChatMessageEntity) {
        store.update { current ->
            require(!current.containsKey(entity.id)) {
                "Chat message already exists: ${entity.id}"
            }
            val positionCollision =
                current.values.any {
                    it.conversationId == entity.conversationId && it.position == entity.position
                }
            require(!positionCollision) {
                "Chat message position already exists: ${entity.conversationId}/${entity.position}"
            }
            current + (entity.id to entity)
        }
    }

    override fun observeByConversationForUser(
        conversationId: String,
        userId: String,
    ): Flow<List<ChatMessageEntity>> =
        store.map { map ->
            map.values
                .filter { it.conversationId == conversationId && it.userId == userId }
                .sortedWith(compareBy<ChatMessageEntity> { it.position }.thenBy { it.createdAt }.thenBy { it.id })
        }

    override suspend fun listByConversationForUser(
        conversationId: String,
        userId: String,
    ): List<ChatMessageEntity> =
        store.value.values
            .filter { it.conversationId == conversationId && it.userId == userId }
            .sortedWith(compareBy<ChatMessageEntity> { it.position }.thenBy { it.createdAt }.thenBy { it.id })

    override suspend fun maxPositionForUser(
        conversationId: String,
        userId: String,
    ): Int =
        store.value.values
            .filter { it.conversationId == conversationId && it.userId == userId }
            .maxOfOrNull { it.position } ?: -1

    override suspend fun updateContentForUser(
        id: String,
        conversationId: String,
        userId: String,
        content: String,
        status: String,
        updatedAt: Long,
    ): Int {
        val current = store.value[id] ?: return 0
        if (current.conversationId != conversationId || current.userId != userId) return 0
        store.update {
            it + (id to current.copy(content = content, status = status, updatedAt = updatedAt))
        }
        return 1
    }

    override suspend fun markInProgressForUser(
        conversationId: String,
        userId: String,
        inProgressStatus: String,
        status: String,
        updatedAt: Long,
    ): Int {
        var changed = 0
        store.update { map ->
            map.mapValues { (_, entity) ->
                if (
                    entity.conversationId == conversationId &&
                    entity.userId == userId &&
                    entity.status == inProgressStatus
                ) {
                    changed++
                    entity.copy(status = status, updatedAt = updatedAt)
                } else {
                    entity
                }
            }
        }
        return changed
    }

    override suspend fun listAllForUser(userId: String): List<ChatMessageEntity> {
        owner.chatReads += "chat_messages" to owner.insideReadSnapshot
        return store.value.values
            .filter { it.userId == userId }
            .sortedWith(
                compareBy<ChatMessageEntity> {
                    it.conversationId
                }.thenBy { it.position }.thenBy { it.createdAt }.thenBy { it.id },
            )
    }

    override suspend fun deleteAllForUser(userId: String): Int {
        val doomed =
            store.value.values
                .filter { it.userId == userId }
                .map { it.id }
        store.update { current -> current - doomed.toSet() }
        return doomed.size
    }

    override suspend fun ownerOfMessage(id: String): String? = store.value[id]?.userId

    override suspend fun ownersOfMessages(ids: List<String>): List<ChatOwnerRow> =
        ids.distinct().mapNotNull { id -> store.value[id]?.let { ChatOwnerRow(id = it.id, userId = it.userId) } }

    override suspend fun ownerAtPosition(
        conversationId: String,
        position: Int,
    ): String? =
        store.value.values
            .firstOrNull { it.conversationId == conversationId && it.position == position }
            ?.userId

    override suspend fun deleteAtPositionForUser(
        conversationId: String,
        position: Int,
        userId: String,
    ): Int {
        val doomed =
            store.value.values
                .filter { it.conversationId == conversationId && it.position == position && it.userId == userId }
                .map { it.id }
        store.update { current -> current - doomed.toSet() }
        return doomed.size
    }

    override suspend fun insertIfAbsent(entity: ChatMessageEntity): Long {
        var inserted = false
        store.update { current ->
            val taken =
                current.containsKey(entity.id) ||
                    current.values.any { it.conversationId == entity.conversationId && it.position == entity.position }
            if (taken) {
                current
            } else {
                inserted = true
                current + (entity.id to entity)
            }
        }
        return if (inserted) 1L else -1L
    }

    /** Takes one message out, under the profile that owns it. */
    override suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int {
        val current = store.value[id] ?: return 0
        if (current.userId != userId) return 0
        store.update { it - id }
        return 1
    }
}

/**
 * The recaps of a user — one row per period that has been recapped.
 *
 * The same shape as the Room table: the unique key is `(user_id, period,
 * period_start)`, so a second recap of the same period is refused rather than
 * sitting next to the first.
 */
private class FakeRecapDao(private val store: MutableStateFlow<Map<String, RecapEntity>>) : RecapDao {
    override fun watchAll(userId: String): Flow<List<RecapEntity>> =
        store.map { rows ->
            rows.values
                .filter { it.userId == userId }
                .sortedByDescending { it.periodStart }
        }

    override suspend fun find(
        userId: String,
        period: String,
        periodStart: Long,
    ): RecapEntity? =
        store.value.values.firstOrNull {
            it.userId == userId && it.period == period && it.periodStart == periodStart
        }

    override suspend fun insert(entity: RecapEntity): Long {
        var written = false
        store.update { rows ->
            val sameKey =
                rows.values.filter {
                    it.id == entity.id ||
                        (
                            it.userId == entity.userId &&
                                it.period == entity.period &&
                                it.periodStart == entity.periodStart
                        )
                }
            if (sameKey.isNotEmpty()) {
                // The Room table refuses the write: the unique index says that
                // a period holds one recap, and the refusal is the index's own.
                rows
            } else {
                written = true
                rows + (entity.id to entity)
            }
        }
        return if (written) 1L else -1L
    }

    override suspend fun deleteAllForUser(userId: String): Int {
        val doomed =
            store.value.values
                .filter { it.userId == userId }
                .map { it.id }
        store.update { it - doomed.toSet() }
        return doomed.size
    }
}

/**
 * What the user did inside a window, read from the fake's own stores.
 *
 * The same filters the SQL applies: the owner's rows only, the window's bounds
 * half-open, and the soft-deleted rows excluded where the table has them.
 */
private class FakeRecapActivityDao(
    private val tasks: MutableStateFlow<Map<String, TaskEntity>>,
    private val projects: MutableStateFlow<Map<String, ProjectEntity>>,
    private val notes: MutableStateFlow<Map<String, NoteEntity>>,
    private val timeEntries: MutableStateFlow<Map<String, TimeEntryEntity>>,
) : RecapActivityDao {
    override suspend fun completedTasks(
        userId: String,
        startMs: Long,
        endMs: Long,
        limit: Int,
    ): List<CompletedTaskRow> =
        tasks.value.values
            .filter { task -> task.completedAt?.let { it in startMs until endMs } == true && task.userId == userId }
            .sortedByDescending { it.completedAt ?: 0L }
            .take(limit)
            .map { task ->
                CompletedTaskRow(
                    title = task.title,
                    projectName =
                        task.projectId
                            ?.let { id -> projects.value[id] }
                            ?.takeIf { it.deletedAt == null }
                            ?.name,
                )
            }

    override suspend fun completedCount(
        userId: String,
        startMs: Long,
        endMs: Long,
    ): Int =
        tasks.value.values.count { task ->
            task.userId == userId && task.completedAt?.let { it in startMs until endMs } == true
        }

    override suspend fun notesCreated(
        userId: String,
        startMs: Long,
        endMs: Long,
    ): Int =
        notes.value.values.count { note ->
            note.userId == userId &&
                note.createdAt >= startMs &&
                note.createdAt < endMs &&
                note.deletedAt == null
        }

    override suspend fun trackedMillis(
        userId: String,
        startMs: Long,
        endMs: Long,
    ): Long =
        timeEntries.value.values
            .filter { entry ->
                entry.userId == userId &&
                    entry.deletedAt == null &&
                    entry.startedAt < endMs &&
                    (entry.endedAt ?: endMs) > startMs
            }.sumOf { entry ->
                val from = maxOf(entry.startedAt, startMs)
                val until = minOf(entry.endedAt ?: endMs, endMs)
                (until - from).coerceAtLeast(0)
            }
}
