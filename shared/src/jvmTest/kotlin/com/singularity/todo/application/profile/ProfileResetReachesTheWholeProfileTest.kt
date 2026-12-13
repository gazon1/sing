package com.singularity.todo.application.profile

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.singularity.todo.core.attachments.AttachmentEntity
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationEntity
import com.singularity.todo.core.config.RemoteConfigCacheEntity
import com.singularity.todo.core.database.AgendaViewEntity
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.ChecklistItemEntity
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.LlmUsageEntity
import com.singularity.todo.core.database.NoteEntity
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.ProjectEntity
import com.singularity.todo.core.database.ProjectInheritedTagGroupCrossRef
import com.singularity.todo.core.database.ProjectReminderEntity
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.SavedSearchEntity
import com.singularity.todo.core.database.TagEntity
import com.singularity.todo.core.database.TagGroupEntity
import com.singularity.todo.core.database.TaskDependencyCrossRef
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.database.TaskReminderEntity
import com.singularity.todo.core.database.TaskTagCrossRef
import com.singularity.todo.core.database.textIndex
import com.singularity.todo.core.draft.DataStoreDraftStore
import com.singularity.todo.core.draft.DraftStore
import com.singularity.todo.core.draft.FakeDraftStore
import com.singularity.todo.core.draft.UserScopedDraftStore
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.core.sync.RemoteConfigEntity
import com.singularity.todo.core.sync.SyncDeadLetterEntity
import com.singularity.todo.core.sync.SyncOutboxEntity
import com.singularity.todo.core.sync.SyncShadowEntity
import com.singularity.todo.core.sync.SyncStateEntity
import com.singularity.todo.core.text.FieldOwnedText
import com.singularity.todo.feature.agenda.data.SavedAgendaViewsRepositoryImpl
import com.singularity.todo.feature.ai.chat.data.ChatConversationEntity
import com.singularity.todo.feature.ai.chat.data.ChatMessageEntity
import com.singularity.todo.feature.calendarSync.data.CalendarImportEventEntity
import com.singularity.todo.feature.calendarSync.data.CalendarSyncStateEntity
import com.singularity.todo.feature.calendarSync.data.CalendarSyncTaskMapEntity
import com.singularity.todo.feature.calendarSync.data.GoogleEventShadowEntity
import com.singularity.todo.feature.notes.data.NotesRepositoryImpl
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.projects.data.ProjectsRepositoryImpl
import com.singularity.todo.feature.proposals.data.AiProposalEntity
import com.singularity.todo.feature.proposals.data.ProposalItemEntity
import com.singularity.todo.feature.tags.data.TagGroupRepositoryImpl
import com.singularity.todo.feature.tags.data.TagsRepositoryImpl
import com.singularity.todo.feature.tasks.data.TaskRepositoryImpl
import com.singularity.todo.feature.tasks.domain.logic.DependencyValidatorImpl
import com.singularity.todo.feature.tasks.domain.model.TaskDraftKeys
import com.singularity.todo.feature.tasks.domain.model.TaskKind
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.feature.tasks.domain.state.TaskDraft
import com.singularity.todo.feature.timetracking.data.TimeEntryEntity
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeUnitOfWork
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The profile reset behind the debug/E2E `reset=content` link, against real SQLite.
 *
 * ## What this pins
 *
 * The reset has to reach *every* table the profile owns. The wipe it grew from
 * reached five things and left twenty-five behind, and a row that survives is a
 * row the next flow sees: a leftover tag shows up in the tag list, a leftover
 * saved search shows up in the search screen, a leftover attachment shows up on
 * the task it belonged to.
 *
 * So this test seeds one row in every table the reset claims to wipe, runs the
 * reset, and says what is left. It also seeds the tables the reset must *not*
 * touch — the profile row, the sync engine's bookkeeping, the remote config
 * cache, the LLM usage log — and says they are still there.
 *
 * ## Why a real database
 *
 * The defect is a *statement* that does not reach the row. A fake DAO would only
 * prove that the fake deletes what the fake deletes.
 *
 * ## The scope
 *
 * The reset is scoped to the active profile: another profile's rows survive it,
 * because the scope is the profile-scoped user id and every row of the profile
 * carries it.
 */
@Tag("slow")
@Tag("slow:data")
class ProfileResetReachesTheWholeProfileTest {
    private val alice = UserId("alice")
    private val bob = UserId("bob")
    private val ownerId = "owner-1"
    private val profileId = "profile-1"

    /** A setting of the app's own, standing in for the preferences the drafts share a file with. */
    private val settingsProbe = stringPreferencesKey("staleness_threshold_days")

    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()
    private lateinit var db: AppDatabase
    private lateinit var currentUser: ProfileAwareCurrentUser

    @BeforeTest
    fun setUp() {
        db = fixture.database()
        currentUser = FakeProfileAwareCurrentUser(initialUserId = alice)
    }

    // ─── The claim ──────────────────────────────────────────────────────────────

    @Test
    fun `the reset empties every table it claims to wipe`() =
        runTest {
            seedProfileContent(alice.value)
            seedTablesThatAreNotProfileContent(alice.value)

            resetter().resetContent()

            wipedTables().forEach { (table, rows) ->
                assertEquals(0, rows(), "the reset must leave no row of $table behind")
            }
            assertNull(
                db.proposalDao().getProposal("proposal-${alice.value}"),
                "the reset must leave no ai_proposal row behind",
            )
            assertNull(
                db.proposalItemDao().getItem("proposal-item-${alice.value}"),
                "the reset must leave no ai_proposal_item row behind",
            )
        }

    @Test
    fun `the reset leaves the tables that are not profile content alone`() =
        runTest {
            seedProfileContent(alice.value)
            seedTablesThatAreNotProfileContent(alice.value)

            resetter().resetContent()

            tablesThatAreNotProfileContent().forEach { (table, rows) ->
                assertTrue(rows(), "the reset must not touch $table")
            }
        }

    @Test
    fun `the reset leaves another profile's rows alone`() =
        runTest {
            seedProfileContent(bob.value)

            val before = rowCounts(wipedTables(bob))

            resetter().resetContent()

            assertEquals(
                before,
                rowCounts(wipedTables(bob)),
                "the reset must not reach another profile's rows — not in the tables " +
                    "it wipes, not in the ones it empties",
            )
            assertEquals(
                listOf("task-${bob.value}"),
                db.taskDao().listAllForUser(bob.value).map { it.id },
                "the reset must not reach another profile's rows",
            )
            assertEquals(
                1,
                db.tagDao().listAllForUser(bob.value).size,
                "the reset must not reach another profile's tags",
            )
        }

    @Test
    fun `the reset takes the trashed rows with it`() =
        runTest {
            db.tagDao().upsert(
                TagEntity(
                    id = "tag-trashed",
                    userId = alice.value,
                    name = "Trashed",
                    nameNormalized = "trashed",
                    color = 0,
                    createdAt = 0L,
                    updatedAt = 0L,
                    deletedAt = 1L,
                ),
            )

            resetter().resetContent()

            assertTrue(
                db.tagDao().listAllForUser(alice.value).isEmpty(),
                "a trashed tag is a row the next flow still sees",
            )
        }

    /**
     * The reset takes the drafts with it, and leaves the other preferences alone.
     *
     * ## What the drafts share with the settings
     *
     * The drafts live in the same `DataStore` as the app's settings — one file, two
     * kinds of key. The reset therefore clears the editor's draft keys by name, and
     * not the store's whole namespace: the settings are not the profile's content,
     * and a profile reset that also resets the user's preferences is a reset that
     * does more than it says.
     *
     * The store under test is the real one — the DataStore-backed store behind the
     * user-scoped wrapper, over a real file — because the defect is about which keys
     * a clear reaches, and a fake that stores the drafts in a map of its own cannot
     * show that the settings are in the way.
     */
    @Test
    fun `the reset clears the drafts and leaves the other preferences alone`(
        @TempDir dir: File,
    ) = runTest {
        val dataStore = PreferenceDataStoreFactory.create { File(dir, "user_settings.preferences_pb") }
        val store = UserScopedDraftStore(currentUser, DataStoreDraftStore(dataStore))

        store.save(
            TaskDraftKeys.TASK_CREATE,
            TaskDraft(title = FieldOwnedText.empty().seeded("leftover")),
            TaskDraft.serializer(),
        )
        dataStore.edit { it[settingsProbe] = "37" }

        resetter(draftStore = store).resetContent()

        assertNull(
            store.load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
            "the draft is not in the database, so nothing but the reset's own clear " +
                "can take it away",
        )
        assertEquals(
            "37",
            dataStore.data.first()[settingsProbe],
            "an app setting is not a draft and must survive the reset",
        )
    }

    /**
     * A failure in the middle of the reset leaves the profile whole.
     *
     * ## The defect this pins down
     *
     * The reset touches many tables, and every repository in it writes through a unit
     * of work of its own. Without a transaction around the reset, each of those
     * commits on its own: a failure in the last repository would leave the tables the
     * earlier ones wiped empty, and nothing would record which half of the reset ran.
     * The profile would be half deleted, and a retry would start from a state nobody
     * described.
     *
     * So the reset runs in one transaction, and a failure anywhere in it undoes the
     * whole thing. The task repository fails here, *after* the tags and the tag
     * groups have already been deleted — those are the rows a per-repository
     * transaction would have committed and lost.
     */
    @Test
    fun `a failure in the middle of the reset leaves the profile whole`() =
        runTest {
            seedProfileContent(alice.value)

            val before = rowCounts(wipedTables(alice))

            val failing =
                object : TaskRepository by taskRepo() {
                    override suspend fun deleteAllForCurrentProfile(): Result<Int> =
                        Result.failure(IllegalStateException("the wipe failed"))
                }

            val thrown =
                runCatching { resetter(taskRepository = failing).resetContent() }.exceptionOrNull()

            assertNotNull(thrown, "the reset must fail when a repository fails")
            assertTrue(
                generateSequence(thrown) { it.cause }
                    .any { it.message?.contains("the wipe failed") == true },
                "the failure of the repository must reach the caller, not be swallowed: $thrown",
            )

            assertEquals(
                before,
                rowCounts(wipedTables(alice)),
                "the rollback must leave every table the reset reached as it was — a " +
                    "delete that ran outside the transaction would not come back",
            )
            assertEquals(
                1,
                db.tagDao().listAllForUser(alice.value).size,
                "the tags are deleted before the tasks — a per-repository transaction " +
                    "would have committed them and left the profile half wiped",
            )
            assertEquals(
                1,
                db.tagGroupDao().listAllForUser(alice.value).size,
                "the tag groups are deleted before the tasks too",
            )
            assertEquals(
                1,
                db.taskDao().listAllForUser(alice.value).size,
                "the tasks must still be there",
            )
            assertEquals(
                1,
                db.noteDao().listAllForUser(alice.value).size,
                "the notes must still be there",
            )
            assertEquals(
                1,
                db.savedSearchDao().listAllForUser(alice.value).size,
                "the saved searches must still be there",
            )
        }

    /**
     * The attachment file is deleted — but only after the transaction committed.
     *
     * ## Why the order matters
     *
     * A file is not a row, so a rollback cannot bring it back. Deleting the file
     * inside the transaction would take the attachment's bytes away while the
     * attachment row survives the rollback — a row pointing at a file that is not
     * there any more. The file is therefore collected while the rows still exist and
     * deleted after the commit.
     */
    @Test
    fun `the attachment files are deleted after the reset commits`() =
        runTest {
            val storage = attachmentStorage()
            val path = seedAttachmentFile(storage)

            resetter(attachmentStorage = storage).resetContent()

            assertFalse(
                storage.fileExists(path),
                "the attachment file belongs to the profile the reset just emptied",
            )
            assertTrue(
                db.attachmentDao().listAllForUser(alice.value).isEmpty(),
                "the row and the file go together",
            )
        }

    /**
     * A rollback leaves the attachment files alone.
     *
     * The database transaction rolls back; the file cannot. Deleting it anyway
     * would take the bytes away from a profile that is still there — the profile
     * the rollback put back, row by row.
     */
    @Test
    fun `a rollback leaves the attachment files alone`() =
        runTest {
            val storage = attachmentStorage()
            val path = seedAttachmentFile(storage)

            val failing =
                object : TaskRepository by taskRepo() {
                    override suspend fun deleteAllForCurrentProfile(): Result<Int> =
                        Result.failure(IllegalStateException("the wipe failed"))
                }

            runCatching { resetter(taskRepository = failing, attachmentStorage = storage).resetContent() }

            assertTrue(
                storage.fileExists(path),
                "the transaction rolled back, so the profile is still there — and the file " +
                    "that belongs to it must be there too",
            )
            assertEquals(
                1,
                db.attachmentDao().listAllForUser(alice.value).size,
                "the row is back after the rollback, so the file it points at has to be there",
            )
        }

    @Test
    fun `the reset reports the tables it reached`() =
        runTest {
            val result = resetter().resetContent()

            assertEquals(
                ProfileWipePlan.WIPED.keys.toList() +
                    ProfileWipePlan.EMPTIED_BY_CONSEQUENCE.keys.toList(),
                result.wipedTables,
                "the reset must report exactly the tables the plan says it reaches",
            )
        }

    @Test
    fun `the reset empties the index of the rows it deleted`() =
        runTest {
            seedProfileContent(alice.value)

            indexTables().forEach { (table, content) ->
                assertTrue(
                    countRows(table) > 0,
                    "the index of $content must hold a row before the reset, or the " +
                        "count after it proves nothing",
                )
            }

            resetter().resetContent()

            indexTables().forEach { (table, content) ->
                assertEquals(
                    0,
                    countRows(table),
                    "the reset must leave no row of $table behind: the index of " +
                        "$content mirrors the rows that are gone",
                )
            }
        }

    @Test
    fun `the reset leaves another profile's index rows alone`() =
        runTest {
            seedProfileContent(alice.value)
            seedProfileContent(bob.value)

            resetter().resetContent()

            assertEquals(
                1,
                countRows("tasks_fts"),
                "the index holds the rows of both profiles, and the reset may only " +
                    "take its own",
            )
        }

    // ─── The tables the reset claims ────────────────────────────────────────────

    /**
     * The tables the reset wipes, and how to count what is left in each.
     *
     * A pair rather than a plain list, because "the table is empty" has to be
     * read through a query that reaches the row — the same reason the wipe is a
     * bulk delete and not a sweep.
     */
    private fun wipedTables(uid: UserId = alice): List<Pair<String, suspend () -> Int>> =
        listOf(
            "agenda_views" to { db.agendaViewDao().listAllForUser(uid.value).size },
            "ai_proposal" to { countRowsOfUser("ai_proposal", uid) },
            "ai_proposal_item" to { countRowsOfUser("ai_proposal_item", uid) },
            "attachments" to { db.attachmentDao().listAllForUser(uid.value).size },
            "attachment_annotations" to { db.annotationDao().listAllForUser(uid.value).size },
            "calendar_import_event" to { db.calendarImportEventDao().getAll(uid.value).size },
            "calendar_sync_task_map" to { db.calendarSyncTaskMapDao().getAll(uid.value).size },
            "chat_conversations" to { db.chatConversationDao().listAllForUser(uid.value).size },
            "chat_messages" to { db.chatMessageDao().listAllForUser(uid.value).size },
            "checklist_items" to { db.checklistDao().listAllForUser(uid.value).size },
            "google_event_shadow" to { db.googleEventShadowDao().getAll(uid.value).size },
            "notes" to { db.noteDao().listAllForUser(uid.value).size },
            "project_reminders" to { db.projectReminderDao().listAllForUser(uid.value).size },
            "projects" to { db.projectDao().listAllForUser(uid.value).size },
            "project_tag_groups" to { db.projectInheritedTagGroupDao().listAllForUser(uid.value).size },
            "saved_searches" to { db.savedSearchDao().listAllForUser(uid.value).size },
            "tag_groups" to { db.tagGroupDao().listAllForUser(uid.value).size },
            "tags" to { db.tagDao().listAllForUser(uid.value).size },
            "task_dependencies" to { db.taskDao().listAllDependenciesForUser(uid.value).size },
            "task_reminders" to { db.reminderDao().listAllForUser(uid.value).size },
            "tasks" to { db.taskDao().listAllForUser(uid.value).size },
            "task_tags" to { db.taskDao().listAllTagsForUser(uid.value).size },
            "time_entries" to { db.timeEntryDao().listAllForUser(uid.value).size },
        )

    /**
     * The rows of the tables, counted before and after a reset.
     *
     * The counts are a fact about the database, so they are taken from the tables
     * themselves: a table the reset does not reach and a table it reaches but
     * cannot roll back both have to show up in the difference.
     */
    private suspend fun rowCounts(tables: List<Pair<String, suspend () -> Int>>): Map<String, Int> =
        tables.map { (table, rows) -> table to rows() }.toMap()

    /**
     * The tables the reset must leave alone, and how to tell that it did.
     *
     * Each one is a thing a profile reset must not touch, and the reason is in
     * `docs/architecture/wipe-inventory.md`.
     */
    private fun tablesThatAreNotProfileContent(): List<Pair<String, suspend () -> Boolean>> =
        listOf(
            "profiles" to { db.profileDao().listAll().isNotEmpty() },
            "llm_usage" to {
                db
                    .llmUsageDao()
                    .observeRecent(profileId, 10)
                    .first()
                    .isNotEmpty()
            },
            "remote_configs" to { db.remoteConfigDao().getDefault() != null },
            "remote_config_cache" to { db.remoteConfigCacheDao().getDefault() != null },
            "sync_state" to { db.syncStateDao().get(ownerId, profileId) != null },
            "sync_shadow" to { db.syncShadowDao().get(ownerId, profileId, "task", "task-${alice.value}") != null },
            "sync_outbox" to { db.syncOutboxDao().countForOwner(ownerId) > 0 },
            "sync_dead_letter" to { db.syncDeadLetterDao().countForOwner(ownerId) > 0 },
            "calendar_sync_state" to {
                db.calendarSyncStateDao().get(alice.value, "google", "primary") != null
            },
        )

    /**
     * The index tables, and the table each one mirrors.
     *
     * Read from the plan rather than written here, so the test and the reset
     * cannot disagree about which index mirrors what.
     */
    private fun indexTables(): List<Pair<String, String>> =
        ProfileWipePlan.EMPTIED_BY_CONSEQUENCE.entries.map { (index, content) ->
            index to content
        }

    /**
     * The rows of a table, counted by the database itself.
     *
     * An index table has no DAO of its own — nothing writes to it, so there is
     * nothing to write through — and a DAO method with one caller and one
     * purpose would be a method that exists only for this test. The count is a
     * fact about the table, so it is asked of the table.
     */
    private fun countRows(table: String): Int {
        val connection = fixture.connect()
        try {
            val statement = connection.prepare("SELECT count(*) FROM $table")
            try {
                statement.step()
                return statement.getLong(0).toInt()
            } finally {
                statement.close()
            }
        } finally {
            connection.close()
        }
    }

    /**
     * The rows of a table that belong to [uid], counted by the database itself.
     *
     * The two proposal tables are the ones the wipe reaches that no DAO counts
     * by user: a proposal carries its owner, and its items carry the proposal
     * they hang off. The count is a fact about the tables, so it is asked of
     * them - the same reason `countRows` asks the table rather than a DAO.
     */
    private fun countRowsOfUser(
        table: String,
        uid: UserId,
    ): Int {
        val sql =
            when (table) {
                "ai_proposal" -> {
                    "SELECT count(*) FROM ai_proposal WHERE user_id = ?"
                }

                "ai_proposal_item" -> {
                    "SELECT count(*) FROM ai_proposal_item WHERE proposal_id IN " +
                        "(SELECT id FROM ai_proposal WHERE user_id = ?)"
                }

                else -> {
                    error("no per-user count is defined for $table")
                }
            }
        val connection = fixture.connect()
        try {
            val statement = connection.prepare(sql)
            try {
                statement.bindText(1, uid.value)
                statement.step()
                return statement.getLong(0).toInt()
            } finally {
                statement.close()
            }
        } finally {
            connection.close()
        }
    }

    // ─── Seeding ────────────────────────────────────────────────────────────────

    private suspend fun seedProfileContent(uid: String) {
        seedTaskGraph(uid)
        seedNotesAndProjects(uid)
        seedTags(uid)
        seedRemindersAndTime(uid)
        seedSearchesAndAttachments(uid)
        seedProposals(uid)
        seedCalendar(uid)
        seedChat(uid)
    }

    private suspend fun seedChat(uid: String) {
        db.chatConversationDao().upsertConversation(
            ChatConversationEntity(
                id = "chat-conv-$uid",
                userId = uid,
                createdAt = 0L,
                updatedAt = 0L,
            ),
        )
        db.chatMessageDao().insertMessage(
            ChatMessageEntity(
                id = "chat-msg-$uid",
                conversationId = "chat-conv-$uid",
                userId = uid,
                role = "User",
                content = "hello",
                status = "Completed",
                position = 0,
                createdAt = 0L,
                updatedAt = 0L,
            ),
        )
    }

    private suspend fun seedTaskGraph(uid: String) {
        db.taskDao().upsert(
            TaskEntity(
                id = "task-$uid",
                title = "Task",
                description = null,
                priority = TaskPriority.None,
                kind = TaskKind.Task,
                projectId = null,
                dueDate = null,
                dueTime = null,
                startDate = null,
                startTime = null,
                endDate = null,
                endTime = null,
                accentColor = null,
                emoji = null,
                completedAt = null,
                archivedAt = null,
                createdAt = 0L,
                updatedAt = 0L,
                userId = uid,
            ),
        )
        db.taskDao().upsertTagCrossRef(TaskTagCrossRef(taskId = "task-$uid", tagId = "tag-$uid"))
        db.taskDao().upsertDependency(
            TaskDependencyCrossRef(taskId = "task-$uid", dependsOnTaskId = "task-$uid"),
        )
        db.checklistDao().upsert(
            ChecklistItemEntity(
                id = "checklist-$uid",
                taskId = "task-$uid",
                title = "Subtask",
                createdAt = 0L,
                updatedAt = 0L,
            ),
        )
    }

    private suspend fun seedNotesAndProjects(uid: String) {
        db.noteDao().upsert(
            NoteEntity(
                id = "note-$uid",
                userId = uid,
                title = "Note",
                bodyMarkdown = "body",
                bodyHtml = null,
                parentNoteId = null,
                createdAt = 0L,
                updatedAt = 0L,
                deletedAt = null,
                archivedAt = null,
            ),
        )
        db.projectDao().upsert(
            ProjectEntity(
                id = "project-$uid",
                userId = uid,
                name = "Project",
                color = 0,
                icon = null,
                description = null,
                createdAt = 0L,
                updatedAt = 0L,
                dueDate = null,
                team = null,
                isDeleted = false,
                deletedAt = null,
                parentId = null,
                externalId = null,
            ),
        )
        db.projectInheritedTagGroupDao().insert(
            ProjectInheritedTagGroupCrossRef(projectId = "project-$uid", tagGroupId = "tag-group-$uid"),
        )
        db.agendaViewDao().upsert(
            AgendaViewEntity(
                id = "view-$uid",
                userId = uid,
                name = "View",
                sectionsJson = "[]",
                createdAt = 0L,
                updatedAt = 0L,
            ),
        )
    }

    private suspend fun seedTags(uid: String) {
        db.tagDao().upsert(
            TagEntity(
                id = "tag-$uid",
                userId = uid,
                name = "Tag",
                nameNormalized = "tag",
                color = 0,
                createdAt = 0L,
                updatedAt = 0L,
                deletedAt = null,
            ),
        )
        db.tagGroupDao().upsert(
            TagGroupEntity(
                id = "tag-group-$uid",
                userId = uid,
                name = "Group",
                color = 0,
                createdAt = 0L,
                updatedAt = 0L,
            ),
        )
    }

    private suspend fun seedRemindersAndTime(uid: String) {
        db.reminderDao().upsert(
            TaskReminderEntity(
                id = "reminder-$uid",
                taskId = "task-$uid",
                userId = uid,
                type = "gentle",
                offsetMinutes = -10,
                fireAt = 0L,
                recurringPattern = null,
                viewId = null,
                createdAt = 0L,
                updatedAt = 0L,
            ),
        )
        db.projectReminderDao().upsert(
            ProjectReminderEntity(
                id = "project-reminder-$uid",
                projectId = "project-$uid",
                userId = uid,
                fireAt = 0L,
                createdAt = 0L,
                updatedAt = 0L,
            ),
        )
        db.timeEntryDao().upsert(
            TimeEntryEntity(
                id = "time-$uid",
                taskId = "task-$uid",
                userId = uid,
                startedAt = 0L,
                endedAt = 1L,
                kind = "Work",
                source = "Manual",
                note = null,
                createdAt = 0L,
                updatedAt = 0L,
            ),
        )
    }

    private suspend fun seedSearchesAndAttachments(uid: String) {
        db.savedSearchDao().upsert(
            SavedSearchEntity(
                id = "search-$uid",
                userId = uid,
                name = "Search",
                queryString = "q",
                createdAt = 0L,
                updatedAt = 0L,
            ),
        )
        db.attachmentDao().upsert(
            AttachmentEntity(
                id = "attachment-$uid",
                taskId = "task-$uid",
                userId = uid,
                type = "File",
                createdAt = 0L,
                updatedAt = 0L,
            ),
        )
        db.annotationDao().upsert(
            AttachmentAnnotationEntity(
                id = "annotation-$uid",
                attachmentId = "attachment-$uid",
                userId = uid,
                rangeStart = 0,
                rangeEnd = 1,
                quote = "q",
                createdAt = 0L,
                updatedAt = 0L,
            ),
        )
    }

    private suspend fun seedProposals(uid: String) {
        db.proposalDao().upsertProposal(
            AiProposalEntity(
                id = "proposal-$uid",
                userId = uid,
                source = "ai",
                status = "Pending",
                targetKind = "TASK",
                targetId = "task-$uid",
                createdAt = 0L,
                updatedAt = 0L,
            ),
        )
        db.proposalItemDao().upsertItem(
            ProposalItemEntity(
                id = "proposal-item-$uid",
                proposalId = "proposal-$uid",
                kindJson = "{}",
                targetId = "task-$uid",
                humanSummary = "A change",
                status = "Pending",
                fingerprint = "fp-$uid",
                sortOrder = 0,
            ),
        )
    }

    private suspend fun seedCalendar(uid: String) {
        db.calendarImportEventDao().upsert(
            CalendarImportEventEntity(
                userId = uid,
                eventId = "event-$uid",
                calendarId = "primary",
                lastSyncedAt = 0L,
                importedAt = 0L,
            ),
        )
        db.calendarSyncTaskMapDao().upsert(
            CalendarSyncTaskMapEntity(
                taskId = "task-$uid",
                userId = uid,
                calendarId = "primary",
                eventId = 1L,
                syncedAt = 0L,
            ),
        )
        db.googleEventShadowDao().upsert(
            GoogleEventShadowEntity(
                userId = uid,
                eventId = "event-$uid",
                calendarId = "primary",
                baseJson = "{}",
                lastSyncedAt = 0L,
            ),
        )
    }

    private suspend fun seedTablesThatAreNotProfileContent(uid: String) {
        db.profileDao().upsert(
            ProfileEntity(
                id = profileId,
                name = "Default",
                emoji = "🔹",
                colorIdx = 0,
                isDefault = true,
                createdAt = 0L,
                updatedAt = 0L,
            ),
        )
        db.llmUsageDao().upsert(
            LlmUsageEntity(
                id = "llm-$uid",
                profileId = profileId,
                toolName = "tool",
                modelId = "model",
                inputTokens = 1,
                outputTokens = 1,
                totalTokens = 2,
                costUsdMicros = null,
                durationMs = 1L,
                createdAt = 0L,
                error = null,
            ),
        )
        db.remoteConfigDao().upsert(
            RemoteConfigEntity(
                id = "default",
                supabaseUrl = "https://example.invalid",
                anonKey = "key",
                updatedAt = 0L,
            ),
        )
        db.remoteConfigCacheDao().upsert(
            RemoteConfigCacheEntity(snapshotJson = "{}", fetchedAtEpochMillis = 0L),
        )
        db.syncStateDao().insertIfAbsent(SyncStateEntity(ownerId = ownerId, profileId = profileId))
        db.syncShadowDao().upsert(
            SyncShadowEntity(
                ownerId = ownerId,
                profileId = profileId,
                entityType = "task",
                entityId = "task-$uid",
                confirmedJson = "{}",
            ),
        )
        db.syncOutboxDao().insert(
            SyncOutboxEntity(
                patchId = "patch-$uid",
                ownerId = ownerId,
                entityId = "task-$uid",
                entityType = "task",
                payload = "{}",
                createdAt = 0L,
            ),
        )
        db.syncDeadLetterDao().insert(
            SyncDeadLetterEntity(
                patchId = "dead-$uid",
                ownerId = ownerId,
                entityId = "task-$uid",
                entityType = "task",
                payload = "{}",
                createdAt = 0L,
                failedAt = 0L,
                attempts = 1,
            ),
        )
        db.calendarSyncStateDao().upsert(
            CalendarSyncStateEntity(
                userId = uid,
                provider = "google",
                calendarId = "primary",
            ),
        )
    }

    // ─── The resetter under test ────────────────────────────────────────────────

    private fun resetter(
        taskRepository: TaskRepository = taskRepo(),
        draftStore: DraftStore = FakeDraftStore(),
        attachmentStorage: AttachmentStorage = attachmentStorage(),
    ) = ProfileContentResetCoordinator(
        deps =
            ProfileResetDeps(
                taskRepository = taskRepository,
                notesRepository = notesRepo(),
                projectsRepository = projectsRepo(),
                savedAgendaViewsRepository =
                    SavedAgendaViewsRepositoryImpl(
                        agendaViewDao = db.agendaViewDao(),
                        currentUser = currentUser,
                        clock = Clock.System,
                    ),
                tagsRepository =
                    TagsRepositoryImpl(
                        tagDao = db.tagDao(),
                        clock = Clock.System,
                        currentUser = currentUser,
                        syncRepository = FakeSyncRepository(),
                        unitOfWork = FakeUnitOfWork(),
                    ),
                tagGroupRepository =
                    TagGroupRepositoryImpl(
                        tagGroupDao = db.tagGroupDao(),
                        inheritedTagGroupDao = db.projectInheritedTagGroupDao(),
                        projectDao = db.projectDao(),
                        tagDao = db.tagDao(),
                        clock = Clock.System,
                        currentUser = currentUser,
                        syncRepository = FakeSyncRepository(),
                        unitOfWork = FakeUnitOfWork(),
                    ),
                reminderDao = db.reminderDao(),
                projectReminderDao = db.projectReminderDao(),
                timeEntryDao = db.timeEntryDao(),
                savedSearchDao = db.savedSearchDao(),
                attachmentDao = db.attachmentDao(),
                annotationDao = db.annotationDao(),
                proposalDao = db.proposalDao(),
                proposalItemDao = db.proposalItemDao(),
                calendarImportEventDao = db.calendarImportEventDao(),
                calendarSyncTaskMapDao = db.calendarSyncTaskMapDao(),
                googleEventShadowDao = db.googleEventShadowDao(),
                chatConversationDao = db.chatConversationDao(),
                chatMessageDao = db.chatMessageDao(),
                attachmentStorage = attachmentStorage,
                // The real one, so that the reset's own transaction is a real
                // transaction: a fake would run the block without a transaction and
                // the rollback this test asks about could not happen.
                unitOfWork = RoomUnitOfWork(db),
            ),
        draftStore = draftStore,
        currentUser = currentUser,
    )

    /** The storage the reset deletes the attachment files through. */
    private fun attachmentStorage() = AttachmentStorage(fs = JvmFileSystem(), dir = fixture.directory().absolutePath)

    /**
     * Seeds an attachment with a file behind it, and says where the file is.
     *
     * The row and the file are seeded together, because that is what the reset has
     * to take away together — and because a row without a file would not tell the
     * difference between "the reset deleted the file" and "there was never one".
     */
    private suspend fun seedAttachmentFile(storage: AttachmentStorage): String {
        val path =
            storage
                .saveBytes(
                    taskId = "task-${alice.value}",
                    id = "attachment-file-${alice.value}",
                    data = "bytes".encodeToByteArray(),
                    ext = "txt",
                ).getOrThrow()
        db.attachmentDao().upsert(
            AttachmentEntity(
                id = "attachment-file-${alice.value}",
                taskId = "task-${alice.value}",
                userId = alice.value,
                type = "File",
                localPath = path,
                createdAt = 0L,
                updatedAt = 0L,
            ),
        )
        return path
    }

    private fun taskRepo() =
        TaskRepositoryImpl(
            taskDao = db.taskDao(),
            textIndex = db.textIndex(currentUser),
            clock = Clock.System,
            currentUser = currentUser,
            syncRepository = FakeSyncRepository(),
            dependencyValidator = DependencyValidatorImpl(db.taskDao(), currentUser),
            unitOfWork = FakeUnitOfWork(),
        )

    private fun notesRepo() =
        NotesRepositoryImpl(
            noteDao = db.noteDao(),
            textIndex = db.textIndex(currentUser),
            clock = Clock.System,
            currentUser = currentUser,
            syncRepository = FakeSyncRepository(),
            unitOfWork = FakeUnitOfWork(),
        )

    private fun projectsRepo() =
        ProjectsRepositoryImpl(
            projectDao = db.projectDao(),
            inheritedTagGroupDao = db.projectInheritedTagGroupDao(),
            clock = Clock.System,
            currentUser = currentUser,
            syncRepository = FakeSyncRepository(),
            unitOfWork = FakeUnitOfWork(),
        )
}
