package com.singularity.todo.application.profile

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.singularity.todo.core.attachments.AttachmentCleanupEntity
import com.singularity.todo.core.attachments.AttachmentEntity
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationEntity
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.config.RemoteConfigCacheEntity
import com.singularity.todo.core.database.AfterCommitFailure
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
import com.singularity.todo.core.sync.ProfileLifecycleOutboxEntity
import com.singularity.todo.core.sync.ProfileLifecycleStateEntity
import com.singularity.todo.core.sync.ProfileTombstoneEntity
import com.singularity.todo.core.sync.RemoteConfigEntity
import com.singularity.todo.core.sync.SyncDeadLetterEntity
import com.singularity.todo.core.sync.SyncOutboxEntity
import com.singularity.todo.core.sync.SyncRepository
import com.singularity.todo.core.sync.SyncScope
import com.singularity.todo.core.sync.SyncShadowEntity
import com.singularity.todo.core.sync.SyncStateEntity
import com.singularity.todo.core.text.FieldOwnedText
import com.singularity.todo.core.wipe.ProfileCleanupObligationEntity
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
import com.singularity.todo.feature.tags.TagsRepository
import com.singularity.todo.feature.tags.data.TagGroupRepositoryImpl
import com.singularity.todo.feature.tags.data.TagsRepositoryImpl
import com.singularity.todo.feature.tasks.data.TaskRepositoryImpl
import com.singularity.todo.feature.tasks.domain.logic.DependencyValidatorImpl
import com.singularity.todo.feature.tasks.domain.model.EditorDraftKey
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskDraftKeys
import com.singularity.todo.feature.tasks.domain.model.TaskKind
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.feature.tasks.domain.state.TaskDraft
import com.singularity.todo.feature.timetracking.data.TimeEntryEntity
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeUnitOfWork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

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

    /** A second setting, so the test says that the settings survive as a namespace and not as one key. */
    private val appearanceProbe = stringPreferencesKey("appearance_theme")

    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()
    private lateinit var db: AppDatabase
    private lateinit var authRepository: FakeAuthRepository
    private lateinit var currentUser: ProfileAwareCurrentUser

    /**
     * The clock the repositories under test read.
     *
     * A fixed one: nothing in this test depends on the time of day, and a wall
     * clock makes the seeded rows differ from run to run — a difference nothing
     * reads, and one that makes a failing run impossible to reproduce.
     */
    private val clock = FakeClock()

    @BeforeTest
    fun setUp() {
        db = fixture.database()
        authRepository = FakeAuthRepository(Session.Anonymous(alice))
        currentUser = FakeProfileAwareCurrentUser(authRepository)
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
    fun `a profile switch during the reset cannot redirect later participants`() =
        runTest {
            seedProfileContent(alice.value)
            seedProfileContent(bob.value)
            val sync = FakeSyncRepository()
            val tagsDelegate = tagsRepo(sync)
            val switchingTags =
                object : TagsRepository by tagsDelegate {
                    override suspend fun deleteAllForUser(userId: UserId): Result<Int> {
                        assertEquals(alice, userId, "the reset must pass its captured identity")
                        authRepository.setUserId(bob)
                        return tagsDelegate.deleteAllForUser(userId)
                    }
                }

            resetter(
                syncRepository = sync,
                taskRepository = taskRepo(syncRepository = sync),
                tagsRepository = switchingTags,
            ).resetContent()

            assertEquals(bob, currentUser.scopedUserId.value, "the test must really switch the active profile")
            assertTrue(
                db.taskDao().listAllForUser(alice.value).isEmpty(),
                "the profile captured at reset entry is the profile the reset wipes",
            )
            assertEquals(
                listOf("task-${bob.value}"),
                db.taskDao().listAllForUser(bob.value).map { it.id },
                "the profile that became active during the reset must keep every row",
            )
            assertEquals(
                1,
                db.tagDao().listAllForUser(bob.value).size,
                "later repository deletes must still target the captured profile",
            )
            assertEquals(
                setOf("task-${alice.value}"),
                sync.enqueuedEntities
                    .filterIsInstance<Task>()
                    .map { it.id.value }
                    .toSet(),
                "a profile switch must not add tombstones for the newly active profile",
            )
            assertEquals(
                setOf(SyncScope(ownerId = alice.value, profileId = "default")),
                sync.enqueuedScopes.toSet(),
                "every tombstone must be attributed to the profile captured at reset entry",
            )
        }

    @Test
    fun `a profile switch during the reset keeps the draft cleanup on the captured profile`(
        @TempDir dir: File,
    ) = runTest {
        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "profile_switch_drafts.preferences_pb")
                }
            val delegate = DataStoreDraftStore(dataStore)
            val aliceStore = UserScopedDraftStore(currentUser, delegate)
            val bobStore = UserScopedDraftStore(FakeProfileAwareCurrentUser(initialUserId = bob), delegate)
            aliceStore.save(TaskDraftKeys.TASK_CREATE, leftoverDraft(), TaskDraft.serializer())
            bobStore.save(TaskDraftKeys.TASK_CREATE, leftoverDraft(), TaskDraft.serializer())

            val sync = FakeSyncRepository()
            val tagsDelegate = tagsRepo(sync)
            val switchingTags =
                object : TagsRepository by tagsDelegate {
                    override suspend fun deleteAllForUser(userId: UserId): Result<Int> {
                        authRepository.setUserId(bob)
                        return tagsDelegate.deleteAllForUser(userId)
                    }
                }

            resetter(
                syncRepository = sync,
                taskRepository = taskRepo(sync),
                tagsRepository = switchingTags,
                draftStore = aliceStore,
            ).resetContent()

            assertNull(
                UserScopedDraftStore(FakeProfileAwareCurrentUser(initialUserId = alice), delegate)
                    .load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
                "the reset must clear the drafts of the profile captured at entry",
            )
            assertNotNull(
                bobStore.load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
                "the profile that became active must keep its drafts",
            )
        } finally {
            storeScope.cancel()
        }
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
     *
     * ## Where the keys come from
     *
     * The keys are the ones the editors write, read from the constants of
     * `TaskDraftKeys` — not from `TaskDraftKeys.EDITOR_RESTORE_PREFIXES`, which is
     * the list the *reset* clears. A test whose expectations come from the list
     * under test proves nothing: a new prefill key would enter the cleanup list,
     * enter the expectations with it, and the reset would clear it while the test
     * said nothing about whether the two lists still agree.
     *
     * The two lists are separate members of the same object, and the agreement
     * between them is a real thing to check: `every draft key the editors write is
     * inside the namespace the reset clears` asks it directly.
     *
     * The section key is a prefix, because the section ids are not known ahead of
     * time, so several of them are written here: a clear that reaches one section
     * and not the next is a clear that reaches the prefix by accident.
     */
    @Test
    fun `the reset clears every editor draft and leaves the other preferences alone`(
        @TempDir dir: File,
    ) = runTest {
        // The store's scope has an owner: the DataStore factory would otherwise
        // create a scope of its own that nobody cancels, and the collector behind
        // the file outlives the test.
        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "user_settings.preferences_pb")
                }
            val store = UserScopedDraftStore(currentUser, DataStoreDraftStore(dataStore))
            val otherProfile =
                UserScopedDraftStore(
                    FakeProfileAwareCurrentUser(initialUserId = bob),
                    DataStoreDraftStore(dataStore),
                )

            val editorKeys = editorScenarioDraftKeys()

            editorKeys.forEach { key ->
                store.save(key, leftoverDraft(), TaskDraft.serializer())
            }

            // The preferences the drafts share the file with.
            dataStore.edit { it[settingsProbe] = "37" }
            dataStore.edit { it[appearanceProbe] = "dark" }

            // Another profile's draft: the drafts are scoped to the profile that wrote
            // them, so the reset of one profile must not reach another one's.
            otherProfile.save(TaskDraftKeys.TASK_CREATE, leftoverDraft(), TaskDraft.serializer())

            // The preconditions. A reset test that asserts "the draft is gone" without
            // asserting "the draft was there" passes when the save never happened —
            // and a save that silently does nothing is exactly what a broken store
            // looks like from here.
            editorKeys.forEach { key ->
                assertNotNull(
                    store.load(key, TaskDraft.serializer()),
                    "the draft at $key must be on disk before the reset — a reset that " +
                        "finds nothing proves nothing",
                )
            }
            assertEquals(
                "37",
                dataStore.data.first()[settingsProbe],
                "the setting must be on disk before the reset, or its survival proves nothing",
            )
            assertNotNull(
                otherProfile.load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
                "the other profile's draft must be on disk before the reset",
            )

            resetter(draftStore = store).resetContent()

            editorKeys.forEach { key ->
                assertNull(
                    store.load(key, TaskDraft.serializer()),
                    "the draft at $key is not in the database, so nothing but the reset's " +
                        "own clear can take it away",
                )
            }
            assertEquals(
                "37",
                dataStore.data.first()[settingsProbe],
                "an app setting is not a draft and must survive the reset",
            )
            assertEquals(
                "dark",
                dataStore.data.first()[appearanceProbe],
                "the second setting must survive too — the reset clears named draft keys, " +
                    "not the settings' namespace",
            )
            assertNotNull(
                otherProfile.load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
                "another profile's draft is not this profile's content — the reset must " +
                    "not reach it",
            )

            // And nothing of this profile's draft namespace is left, whatever key it
            // was written under: the drafts above are the ones the test wrote, and a
            // draft the editor wrote under a key the test does not know about would
            // still be there.
            val leftovers =
                dataStore.data
                    .first()
                    .asMap()
                    .keys
                    .map { it.name }
                    .filter { name ->
                        TaskDraftKeys.EDITOR_RESTORE_PREFIXES.any { prefix ->
                            name.startsWith("${alice.value}:$prefix")
                        }
                    }
            assertTrue(
                leftovers.isEmpty(),
                "the reset must leave no draft of this profile behind, not even one written " +
                    "under a key the test did not write: $leftovers",
            )
        } finally {
            storeScope.cancel()
        }
    }

    /**
     * A failure while clearing the drafts reaches the caller.
     *
     * The drafts live outside the database, so the Room transaction cannot cover
     * them and the reset cannot roll them back. What it can do is fail loudly: a
     * reset that reports success while its draft cleanup failed is a reset that
     * says the profile is empty while the editor still restores a draft from it.
     */
    @Test
    fun `a failure while clearing the drafts reaches the caller`() =
        runTest {
            val thrown =
                runCatching {
                    resetter(
                        draftStore =
                            RefusingPrefixDraftStore(
                                FakeDraftStore(),
                                failOn = TaskDraftKeys.EDITOR_RESTORE_PREFIXES.first(),
                            ),
                    ).resetContent()
                }.exceptionOrNull()

            assertNotNull(thrown, "the reset must fail when the draft cleanup fails")
            assertTrue(
                generateSequence(thrown) { it.cause }
                    .any { it is DraftStoreUnavailable },
                "the failure of the draft store must reach the caller, not be swallowed — " +
                    "the reset reports success while the editor still restores a draft: $thrown",
            )
        }

    /**
     * A draft cleanup that fails halfway behaves as the contract says.
     *
     * The clears are separate `DataStore` edits and therefore not atomic: the
     * prefixes cleared so far stay cleared, the failing one and the ones after it
     * are not reached, and the reset fails loudly. The contract is deliberate — the
     * drafts live outside the database, so no Room transaction could cover them
     * anyway, and a half-cleared draft set is recoverable (the editor just finds no
     * draft) while a half-wiped database would not be.
     *
     * The store under test is the real one — the real `DataStore` and the real
     * user-scoped wrapper — so what the test reads back is the state on disk. A
     * store that only recorded the calls would say that the reset asked for the
     * right prefixes; it would not say what the user is left with.
     */
    @Test
    fun `a draft cleanup that fails halfway clears the prefixes before it and no further`(
        @TempDir dir: File,
    ) = runTest {
        val prefixes = TaskDraftKeys.EDITOR_RESTORE_PREFIXES
        val failing = TaskDraftKeys.AGENDA_MULTI_DATE
        val failedAt = prefixes.indexOf(failing)

        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "user_settings.preferences_pb")
                }
            val scoped = UserScopedDraftStore(currentUser, DataStoreDraftStore(dataStore))
            // The failure is a refusal of one clear, not a spy on the calls: the
            // store refuses that prefix and never touches it.
            val store = RefusingPrefixDraftStore(scoped, failOn = failing)

            // A draft under every key the editors write, so that what the
            // test reads back is the state of a profile that had drafts.
            val keys = editorScenarioDraftKeys()
            keys.forEach { key -> scoped.save(key, leftoverDraft(), TaskDraft.serializer()) }
            dataStore.edit { it[settingsProbe] = "37" }

            val thrown = runCatching { resetter(draftStore = store).resetContent() }.exceptionOrNull()

            assertNotNull(thrown, "the reset must fail when the draft cleanup fails")
            assertTrue(
                generateSequence(thrown) { it.cause }.any { it is DraftStoreUnavailable },
                "the failure of the draft store must reach the caller: $thrown",
            )

            // Before the failure: the drafts are gone. The clears are separate
            // edits, so a clear that already happened is not undone by the
            // failure that follows it.
            prefixes.take(failedAt).forEach { prefix ->
                val key = keys.first { it == prefix || it.startsWith(prefix) }
                assertNull(
                    scoped.load(key, TaskDraft.serializer()),
                    "the prefix " + prefix + " was cleared before the failure, and a " +
                        "clear that already happened is not undone by the failure after it",
                )
            }

            // The failing prefix and the ones after it: not reached.
            prefixes.drop(failedAt).forEach { prefix ->
                val key = keys.first { it == prefix || it.startsWith(prefix) }
                assertNotNull(
                    scoped.load(key, TaskDraft.serializer()),
                    "the clear of " + prefix + " did not happen — the store refused it — " +
                        "so the draft under it must still be there",
                )
            }

            // The settings share the file with the drafts, and a refused clear
            // must not take them with it.
            assertEquals(
                "37",
                dataStore.data.first()[settingsProbe],
                "the settings share the file with the drafts — a refused clear must not " +
                    "take them with it",
            )
        } finally {
            storeScope.cancel()
        }
    }

    /**
     * The reset pushes the tombstone of every task it removed.
     *
     * The task repository's bulk delete carries semantics a DAO delete does not:
     * it pushes the tombstone of every task it removes, so the server converges on
     * the same set the device lost. A reset that reached the rows but not the
     * tombstones would leave the server still holding the tasks the device erased.
     */
    @Test
    fun `the reset pushes the tombstone of every task it removed`() =
        runTest {
            seedProfileContent(alice.value)
            // More than one task, so that "every" means every and not "the one".
            seedTask(alice.value, "task-alice-2")
            seedTask(alice.value, "task-alice-3")
            // Another profile's task: the reset must neither delete it nor
            // tombstone it.
            seedTask(bob.value, "task-bob")

            val sync = FakeSyncRepository()
            resetter(taskRepository = taskRepo(syncRepository = sync)).resetContent()

            val tombstones = sync.enqueuedEntities.filterIsInstance<Task>()
            assertEquals(
                setOf("task-alice", "task-alice-2", "task-alice-3"),
                tombstones.map { it.id.value }.toSet(),
                "the reset must push a tombstone of every task it removed — the server " +
                    "converges on the same set the device lost, and a task the server " +
                    "still holds is a task that comes back",
            )
            tombstones.forEach { tombstone ->
                assertNotNull(
                    tombstone.archivedAt,
                    "the tombstone of " + tombstone.id.value + " is the archived copy of " +
                        "the task, not the task itself",
                )
            }

            // The other profile's task is none of this reset's business.
            assertNotNull(
                db.taskDao().getById("task-bob"),
                "another profile's task must survive the reset — the reset is scoped to " +
                    "the profile that is active",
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

                    override suspend fun deleteAllForUser(userId: UserId): Result<Int> =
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
            assertEquals(
                1,
                countRowsOfUser("ai_proposal", alice),
                "the proposals must be back after the rollback — they are wiped inside " +
                    "the same transaction as the rest of the profile",
            )
            assertEquals(
                1,
                countRowsOfUser("ai_proposal_item", alice),
                "the proposal items must be back after the rollback — they are wiped " +
                    "inside the same transaction as the rest of the profile",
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
     * A reset that runs inside another transaction waits for **that** transaction.
     *
     * The profile delete is one: it counts the queue, wipes the content and
     * removes the profile in a single transaction, and the files of the deleted
     * attachments belong to that transaction's commit. A reset that deleted them
     * on its own would take the bytes away from rows a rollback is about to bring
     * back — a row pointing at a file that is not there any more.
     */
    @Test
    fun `the files wait for the commit of the transaction that owns the reset`() =
        runTest {
            val storage = attachmentStorage()
            val path = seedAttachmentFile(storage)

            RoomUnitOfWork(db).writeWithAfterCommit { registerAfterCommit ->
                resetter(attachmentStorage = storage).resetContent(registerAfterCommit)

                assertTrue(
                    storage.fileExists(path),
                    "the file is still there while the transaction that owns the reset is open",
                )
            }

            assertFalse(
                storage.fileExists(path),
                "the file goes when the transaction that owns the reset commits",
            )
            assertTrue(
                db.attachmentCleanupDao().listAll().isEmpty(),
                "the journal row is acknowledged when the cleanup has run",
            )
        }

    @Test
    fun `a rollback of the transaction that owns the reset leaves the file and the row`() =
        runTest {
            val storage = attachmentStorage()
            val path = seedAttachmentFile(storage)

            assertFailsWith<IllegalStateException> {
                RoomUnitOfWork(db).writeWithAfterCommit { registerAfterCommit ->
                    resetter(attachmentStorage = storage).resetContent(registerAfterCommit)
                    error("the transaction fails after the reset")
                }
            }

            assertTrue(
                storage.fileExists(path),
                "the file is still there: a rollback brings the row back and cannot bring " +
                    "the file back, so the file must not have gone before the commit",
            )
            assertEquals(
                1,
                db.attachmentDao().listAllForUser(alice.value).size,
                "the row is back after the rollback",
            )
        }

    /**
     * The drafts wait for the commit of the transaction that owns the reset.
     *
     * ## Why the drafts wait, like the files
     *
     * A draft is not a row either. It lives in the `DataStore` the app's settings
     * share a file with, and no Room transaction reaches it — so a rollback cannot
     * bring a draft back, exactly as it cannot bring a file back.
     *
     * The difference is what the user is left with. A file that went before the
     * commit leaves an attachment row pointing at bytes that are not there; a draft
     * that went before the commit leaves a profile that is still there, still whole,
     * and without the text the user had typed into it. The delete that was rolled
     * back did not happen, and the work that belonged to it did.
     *
     * So the clear of the drafts waits for the commit of the transaction that owns
     * the reset — the same wait the files wait for.
     */
    @Test
    fun `the drafts wait for the commit of the transaction that owns the reset`(
        @TempDir dir: File,
    ) = runTest {
        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "user_settings.preferences_pb")
                }
            val store = UserScopedDraftStore(currentUser, DataStoreDraftStore(dataStore))
            store.save(TaskDraftKeys.TASK_CREATE, leftoverDraft(), TaskDraft.serializer())

            RoomUnitOfWork(db).writeWithAfterCommit { registerAfterCommit ->
                resetter(draftStore = store).resetContent(registerAfterCommit)

                assertNotNull(
                    store.load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
                    "the draft is still there while the transaction that owns the reset is open",
                )
            }

            assertNull(
                store.load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
                "the draft goes when the transaction that owns the reset commits",
            )
        } finally {
            storeScope.cancel()
        }
    }

    /**
     * A rollback of the transaction that owns the reset leaves the drafts.
     *
     * The rows come back on a rollback. The drafts do not — they are not in the
     * database, and nothing can put them back. So a clear that happened before the
     * rollback took the user's work away over a delete that did not happen.
     */
    @Test
    fun `a rollback of the transaction that owns the reset leaves the drafts`(
        @TempDir dir: File,
    ) = runTest {
        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "user_settings.preferences_pb")
                }
            val store = UserScopedDraftStore(currentUser, DataStoreDraftStore(dataStore))
            store.save(TaskDraftKeys.TASK_CREATE, leftoverDraft(), TaskDraft.serializer())

            assertFailsWith<IllegalStateException> {
                RoomUnitOfWork(db).writeWithAfterCommit { registerAfterCommit ->
                    resetter(draftStore = store).resetContent(registerAfterCommit)
                    error("the transaction fails after the reset")
                }
            }

            assertNotNull(
                store.load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
                "the draft is outside the database: a rollback brings the rows back and " +
                    "cannot bring the draft back, so the draft must not have gone before " +
                    "the commit",
            )
        } finally {
            storeScope.cancel()
        }
    }

    /**
     * A reset that owns its own transaction clears the drafts when it commits.
     *
     * The wait is for the commit of the transaction that owns the reset — and a
     * reset nobody else owns opens one of its own, so the drafts still go. A reset
     * that only cleared them inside the transaction would have been right about the
     * rollback and wrong about the reset itself.
     */
    @Test
    fun `the drafts are cleared when the reset owns the transaction`(
        @TempDir dir: File,
    ) = runTest {
        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "user_settings.preferences_pb")
                }
            val store = UserScopedDraftStore(currentUser, DataStoreDraftStore(dataStore))
            store.save(TaskDraftKeys.TASK_CREATE, leftoverDraft(), TaskDraft.serializer())

            resetter(draftStore = store).resetContent()

            assertNull(
                store.load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
                "the reset owns the transaction, so the drafts go when it commits",
            )
        } finally {
            storeScope.cancel()
        }
    }

    // ─── The obligation that survives the process ──────────────────────────────

    /**
     * A rollback leaves no cleanup obligation behind.
     *
     * The obligation is written in the transaction that owns the reset, so a
     * transaction that fails takes it back with everything else. An obligation that
     * outlived a rollback would pay a cleanup for a wipe that never happened — and
     * the wipe it was about may belong to a profile that is still there.
     */
    @Test
    fun `a rollback of the transaction that owns the reset leaves no cleanup obligation`(
        @TempDir dir: File,
    ) = runTest {
        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "user_settings.preferences_pb")
                }
            val store = UserScopedDraftStore(currentUser, DataStoreDraftStore(dataStore))

            assertFailsWith<IllegalStateException> {
                RoomUnitOfWork(db).writeWithAfterCommit { registerAfterCommit ->
                    resetter(draftStore = store).resetContent(registerAfterCommit)
                    error("the transaction fails after the reset")
                }
            }

            assertTrue(
                db.profileCleanupObligationDao().listAll().isEmpty(),
                "a rollback takes the obligation back with the rows: " +
                    "${db.profileCleanupObligationDao().listAll()}",
            )
        } finally {
            storeScope.cancel()
        }
    }

    /**
     * The commit writes the obligation, and the work that pays it takes it away.
     *
     * The obligation is the durable form of the work that waits for the commit: it
     * is written inside the transaction, so a process that dies between the commit
     * and the work finds it again. The action registered here runs after the commit
     * and before the cleanup, so it sees the obligation as the commit left it.
     */
    @Test
    fun `the commit writes the cleanup obligation and the cleanup takes it away`(
        @TempDir dir: File,
    ) = runTest {
        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "user_settings.preferences_pb")
                }
            val store = UserScopedDraftStore(currentUser, DataStoreDraftStore(dataStore))
            store.save(TaskDraftKeys.TASK_CREATE, leftoverDraft(), TaskDraft.serializer())
            var atCommit: List<ProfileCleanupObligationEntity> = emptyList()

            RoomUnitOfWork(db).writeWithAfterCommit { registerAfterCommit ->
                registerAfterCommit {
                    atCommit = db.profileCleanupObligationDao().listAll()
                }
                resetter(draftStore = store).resetContent(registerAfterCommit)
            }

            assertEquals(1, atCommit.size, "the commit left the obligation behind: $atCommit")
            assertEquals(
                ProfileCleanupObligationEntity.KIND_DRAFTS,
                atCommit.first().kind,
                "the obligation is about the drafts",
            )
            assertTrue(
                db.profileCleanupObligationDao().listAll().isEmpty(),
                "the work that paid the obligation took it away: " +
                    "${db.profileCleanupObligationDao().listAll()}",
            )
            assertNull(
                store.load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
                "the drafts are gone with the obligation",
            )
        } finally {
            storeScope.cancel()
        }
    }

    /**
     * A cleanup that fails leaves the obligation standing.
     *
     * The row is removed only after the drafts are actually gone, so a failure of
     * the clear leaves the promise in place and the next run can keep it. An
     * obligation that was dropped on a failure would take the drafts with it: they
     * would stay in the store for ever, with nothing left to say they were owed.
     */
    @Test
    fun `a failure of the drafts cleanup leaves the obligation for a retry`(
        @TempDir dir: File,
    ) = runTest {
        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "user_settings.preferences_pb")
                }
            val store = UserScopedDraftStore(currentUser, DataStoreDraftStore(dataStore))
            store.save(TaskDraftKeys.TASK_CREATE, leftoverDraft(), TaskDraft.serializer())

            assertFailsWith<AfterCommitFailure> {
                resetter(draftStore = FailingDraftStore(store, alice)).resetContent()
            }

            val pending = db.profileCleanupObligationDao().listAll()
            assertEquals(1, pending.size, "the obligation is still owed: $pending")
            assertEquals(
                ProfileCleanupObligationEntity.draftsObligationId(alice.value),
                pending.first().id,
                "the obligation is the one that was written",
            )
        } finally {
            storeScope.cancel()
        }
    }

    /**
     * The retry finishes the cleanup and takes the obligation away.
     *
     * The obligation is paid by the next run that finds it — the run that starts
     * after the process that owed it died. Clearing the drafts again is harmless,
     * and the row goes away only when the work is done.
     */
    @Test
    fun `a retry finishes the cleanup and takes the obligation away`(
        @TempDir dir: File,
    ) = runTest {
        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "user_settings.preferences_pb")
                }
            val store = UserScopedDraftStore(currentUser, DataStoreDraftStore(dataStore))
            store.save(TaskDraftKeys.TASK_CREATE, leftoverDraft(), TaskDraft.serializer())

            assertFailsWith<AfterCommitFailure> {
                resetter(draftStore = FailingDraftStore(store, alice)).resetContent()
            }
            assertNotNull(
                store.load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
                "the failed cleanup left the draft alone",
            )

            // The next run: a coordinator that knows nothing about the failure and
            // only sees the journal it finds in the database.
            resetter(draftStore = store).resumePendingObligations()

            assertNull(
                store.load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
                "the retry cleared the drafts",
            )
            assertTrue(
                db.profileCleanupObligationDao().listAll().isEmpty(),
                "the paid obligation is gone: ${db.profileCleanupObligationDao().listAll()}",
            )
        } finally {
            storeScope.cancel()
        }
    }

    /**
     * A restart picks the unfinished obligation up.
     *
     * The process that died between the commit and the work is gone, and the next
     * process has to find the obligation in the database — not in the memory of the
     * run that wrote it. The coordinator here is a new one over the same database:
     * it has no memory of the delete that wrote the row, and it pays it anyway.
     */
    @Test
    fun `a restart resumes the obligation that was left behind`(
        @TempDir dir: File,
    ) = runTest {
        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "user_settings.preferences_pb")
                }
            val store = UserScopedDraftStore(currentUser, DataStoreDraftStore(dataStore))
            store.save(TaskDraftKeys.TASK_CREATE, leftoverDraft(), TaskDraft.serializer())

            assertFailsWith<AfterCommitFailure> {
                resetter(draftStore = FailingDraftStore(store, alice)).resetContent()
            }

            // The restart: a fresh coordinator over the same database.
            val restarted = resetter(draftStore = store)
            restarted.resumePendingObligations()

            assertNull(
                store.load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
                "the restart finished the cleanup the dead process owed",
            )
            assertTrue(
                db.profileCleanupObligationDao().listAll().isEmpty(),
                "the paid obligation is gone: ${db.profileCleanupObligationDao().listAll()}",
            )
        } finally {
            storeScope.cancel()
        }
    }

    /**
     * The retry clears the drafts of the profile it is about and nobody else's.
     *
     * The obligation names the identity whose drafts it clears, so a run that pays
     * it cannot wander into the namespace of another profile: the drafts of the
     * other profile are still there afterwards.
     */
    @Test
    fun `the retry does not touch the drafts of another profile`(
        @TempDir dir: File,
    ) = runTest {
        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "user_settings.preferences_pb")
                }
            val store = UserScopedDraftStore(currentUser, DataStoreDraftStore(dataStore))
            val otherStore =
                UserScopedDraftStore(
                    FakeProfileAwareCurrentUser(
                        authRepository = FakeAuthRepository(Session.Anonymous(bob)),
                    ),
                    DataStoreDraftStore(dataStore),
                )
            store.save(TaskDraftKeys.TASK_CREATE, leftoverDraft(), TaskDraft.serializer())
            otherStore.save(TaskDraftKeys.TASK_CREATE, leftoverDraft(), TaskDraft.serializer())
            db.profileCleanupObligationDao().insert(draftsObligation(alice.value, 0L))

            resetter(draftStore = store).resumePendingObligations()

            assertNull(
                store.load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
                "the drafts of the profile the obligation is about are gone",
            )
            assertNotNull(
                otherStore.load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
                "the drafts of another profile are still there",
            )
        } finally {
            storeScope.cancel()
        }
    }

    /**
     * A failing obligation does not hold the other one hostage.
     *
     * The obligations are independent: the drafts of one profile must not wait for
     * the drafts of another. The failure is still reported — the work that is owed
     * has to be visible — but it is reported after the work that could be done was
     * done.
     */
    @Test
    fun `a failing obligation does not block the other one`(
        @TempDir dir: File,
    ) = runTest {
        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "user_settings.preferences_pb")
                }
            val store = UserScopedDraftStore(currentUser, DataStoreDraftStore(dataStore))
            val otherStore =
                UserScopedDraftStore(
                    FakeProfileAwareCurrentUser(
                        authRepository = FakeAuthRepository(Session.Anonymous(bob)),
                    ),
                    DataStoreDraftStore(dataStore),
                )
            store.save(TaskDraftKeys.TASK_CREATE, leftoverDraft(), TaskDraft.serializer())
            otherStore.save(TaskDraftKeys.TASK_CREATE, leftoverDraft(), TaskDraft.serializer())
            db.profileCleanupObligationDao().insert(draftsObligation(alice.value, 0L))
            db.profileCleanupObligationDao().insert(draftsObligation(bob.value, 1L))

            assertFailsWith<IllegalStateException> {
                resetter(draftStore = FailingDraftStore(store, alice)).resumePendingObligations()
            }

            val pending = db.profileCleanupObligationDao().listAll()
            assertEquals(
                listOf(ProfileCleanupObligationEntity.draftsObligationId(alice.value)),
                pending.map { it.id },
                "only the obligation that failed is still owed: $pending",
            )
            assertNotNull(
                store.load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
                "the drafts of the profile whose cleanup failed are still there",
            )
            assertNull(
                otherStore.load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
                "the other obligation was paid even though the first one failed",
            )
        } finally {
            storeScope.cancel()
        }
    }

    /** The obligation that clears the drafts of one profile-scoped identity. */
    private fun draftsObligation(
        scopedUserId: String,
        createdAt: Long,
    ) = ProfileCleanupObligationEntity(
        id = ProfileCleanupObligationEntity.draftsObligationId(scopedUserId),
        kind = ProfileCleanupObligationEntity.KIND_DRAFTS,
        scopedUserId = scopedUserId,
        state = ProfileCleanupObligationEntity.STATE_PENDING,
        createdAt = createdAt,
    )

    /**
     * A draft store that refuses to clear the drafts of one identity.
     *
     * The failure is per identity on purpose: a store that failed for everybody
     * would not say whether one obligation can hold another hostage.
     */
    private class FailingDraftStore(private val delegate: DraftStore, private val failing: UserId) :
        DraftStore by delegate {
        override suspend fun clearPrefixForUser(
            userId: UserId,
            prefix: String,
        ) {
            if (userId == failing) {
                error("the draft store is broken for $userId")
            }
            delegate.clearPrefixForUser(userId, prefix)
        }
    }

    /**
     * A failed attachment deletion does not stop the draft cleanup.
     *
     * The work that waits for the commit is a set of obligations, and one of them
     * failing must not leave the others undone: the drafts still have to go when the
     * attachment files could not. The failure of the files is still reported — and
     * the journal still keeps the paths, so a later run can finish the cleanup.
     */
    @Test
    fun `a failed attachment deletion does not stop the draft cleanup`(
        @TempDir dir: File,
    ) = runTest {
        val expected = AttachmentDeleteUnavailable()
        val failingStorage =
            object : AttachmentStorage(
                fs = JvmFileSystem(),
                dir = fixture.directory().absolutePath,
            ) {
                override suspend fun deleteFile(path: String): Result<Boolean> = Result.failure(expected)
            }
        val path = seedAttachmentFile(failingStorage)

        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "user_settings.preferences_pb")
                }
            val store = UserScopedDraftStore(currentUser, DataStoreDraftStore(dataStore))
            store.save(TaskDraftKeys.TASK_CREATE, leftoverDraft(), TaskDraft.serializer())

            val thrown =
                assertFailsWith<AfterCommitFailure> {
                    resetter(
                        draftStore = store,
                        attachmentStorage = failingStorage,
                    ).resetContent()
                }

            assertSame(
                expected,
                thrown.cause,
                "the failure of the filesystem must reach the caller, not be swallowed",
            )
            assertNull(
                store.load(TaskDraftKeys.TASK_CREATE, TaskDraft.serializer()),
                "the draft cleanup ran even though the file cleanup failed — a failure " +
                    "of one obligation must not leave the others undone",
            )
            assertTrue(
                failingStorage.fileExists(path),
                "a failed delete must leave the file alone",
            )
            assertEquals(
                1,
                db.attachmentCleanupDao().listAll().size,
                "the journal keeps the path, so a later run can finish the cleanup",
            )
        } finally {
            storeScope.cancel()
        }
    }

    /**
     * A failed attachment deletion leaves the file and journal row in place.
     *
     * The failure reaches the caller as an [AfterCommitFailure]: the transaction
     * committed — the rows are gone — and the work that waits for the commit is
     * still owed. The journal keeps the path, so a later run finishes the cleanup.
     */
    @Test
    fun `a failed attachment deletion leaves the file and journal row in place`() =
        runTest {
            val expected = AttachmentDeleteUnavailable()
            val failingStorage =
                object : AttachmentStorage(
                    fs = JvmFileSystem(),
                    dir = fixture.directory().absolutePath,
                ) {
                    override suspend fun deleteFile(path: String): Result<Boolean> = Result.failure(expected)
                }
            val path = seedAttachmentFile(failingStorage)

            val thrown =
                assertFailsWith<AfterCommitFailure> {
                    resetter(attachmentStorage = failingStorage).resetContent()
                }

            assertSame(
                expected,
                thrown.cause,
                "the reset must surface the filesystem failure it met",
            )

            assertTrue(
                failingStorage.fileExists(path),
                "a failed delete must leave the file alone",
            )
            val rows = db.attachmentCleanupDao().listAll()
            assertEquals(1, rows.size)
            assertEquals(path, rows.single().localPath)

            val laterStorage = attachmentStorage()
            resetter(attachmentStorage = laterStorage).resetContent()

            assertFalse(
                laterStorage.fileExists(path),
                "a later reset must finish the pending cleanup",
            )
            assertTrue(
                db.attachmentCleanupDao().listAll().isEmpty(),
                "a later reset must acknowledge the journal row",
            )
        }

    @Test
    fun `a soft-deleted attachment does not protect its file from cleanup`() =
        runTest {
            val storage = attachmentStorage()
            val path =
                storage
                    .saveBytes(
                        taskId = "task-${bob.value}",
                        id = "attachment-soft-deleted",
                        data = "bytes".encodeToByteArray(),
                        ext = "txt",
                    ).getOrThrow()
            db.attachmentDao().upsert(
                AttachmentEntity(
                    id = "attachment-soft-deleted",
                    taskId = "task-${bob.value}",
                    userId = bob.value,
                    type = "File",
                    localPath = path,
                    createdAt = 0L,
                    updatedAt = 0L,
                    deletedAt = 1L,
                ),
            )
            db.attachmentCleanupDao().insert(AttachmentCleanupEntity(localPath = path))

            resetter(attachmentStorage = storage).resetContent()

            assertFalse(
                storage.fileExists(path),
                "a soft-deleted row is not a live owner of the file cleanup was asked to remove",
            )
            assertTrue(
                db.attachmentCleanupDao().listAll().isEmpty(),
                "the cleanup must acknowledge the path once the file is gone",
            )
        }

    @Test
    fun `cleanup jobs are keyed by path so a reused attachment id keeps both paths`() =
        runTest {
            val storage = attachmentStorage()
            val taskId = "task-${alice.value}"
            val attachmentId = "attachment-reused-id"
            val oldPath =
                storage
                    .saveBytes(taskId, attachmentId, "old bytes".encodeToByteArray(), "txt")
                    .getOrThrow()
            val currentPath =
                storage
                    .saveBytes(taskId, attachmentId, "new bytes".encodeToByteArray(), "md")
                    .getOrThrow()
            db.attachmentCleanupDao().insert(AttachmentCleanupEntity(localPath = oldPath))
            db.attachmentDao().upsert(
                AttachmentEntity(
                    id = attachmentId,
                    taskId = taskId,
                    userId = alice.value,
                    type = "File",
                    localPath = currentPath,
                    createdAt = 0L,
                    updatedAt = 0L,
                ),
            )

            resetter(attachmentStorage = storage).resetContent()

            assertFalse(storage.fileExists(oldPath), "the pending job for the old path must not be lost")
            assertFalse(storage.fileExists(currentPath), "the reset must clean the current path too")
            assertTrue(db.attachmentCleanupDao().listAll().isEmpty(), "both jobs must be acknowledged")
        }

    @Test
    fun `a delete that lands before acknowledgement is retried without a second file`() =
        runTest {
            var deleteCalls = 0
            val storage =
                object : AttachmentStorage(
                    fs = JvmFileSystem(),
                    dir = fixture.directory().absolutePath,
                ) {
                    override suspend fun deleteFile(path: String): Result<Boolean> {
                        deleteCalls++
                        val deleted = super.deleteFile(path)
                        return if (deleteCalls == 1) {
                            deleted.getOrThrow()
                            Result.failure(AttachmentDeleteUnavailable())
                        } else {
                            deleted
                        }
                    }
                }
            val path = seedAttachmentFile(storage)

            val thrown =
                assertFailsWith<AfterCommitFailure> {
                    resetter(attachmentStorage = storage).resetContent()
                }

            assertIs<AttachmentDeleteUnavailable>(
                thrown.cause,
                "the failure of the file store is the cause of the owed work",
            )

            assertFalse(storage.fileExists(path), "the first attempt must really remove the file")
            assertEquals(
                1,
                db.attachmentCleanupDao().listAll().size,
                "the process died before acknowledging the outbox row",
            )

            resetter(attachmentStorage = storage).resetContent()

            assertEquals(2, deleteCalls, "the retry must ask the storage about the same path again")
            assertTrue(
                db.attachmentCleanupDao().listAll().isEmpty(),
                "an already absent file is a successful cleanup and must be acknowledged",
            )
        }

    @Test
    fun `cleanup continues after an ordinary failure and returns the first error`() =
        runTest {
            val firstPath =
                attachmentStorage()
                    .saveBytes("task-a-cleanup", "attachment-a", "a".encodeToByteArray(), "txt")
                    .getOrThrow()
            val secondPath =
                attachmentStorage()
                    .saveBytes("task-b-cleanup", "attachment-b", "b".encodeToByteArray(), "txt")
                    .getOrThrow()
            db.attachmentCleanupDao().insert(AttachmentCleanupEntity(localPath = firstPath))
            db.attachmentCleanupDao().insert(AttachmentCleanupEntity(localPath = secondPath))
            val expected = AttachmentDeleteUnavailable()
            val storage =
                object : AttachmentStorage(
                    fs = JvmFileSystem(),
                    dir = fixture.directory().absolutePath,
                ) {
                    override suspend fun deleteFile(path: String): Result<Boolean> =
                        if (path == firstPath) {
                            Result.failure(expected)
                        } else {
                            super.deleteFile(path)
                        }
                }

            val thrown =
                assertFailsWith<AfterCommitFailure> {
                    resetter(attachmentStorage = storage).resetContent()
                }

            assertSame(expected, thrown.cause, "the first ordinary failure must reach the caller")
            assertTrue(storage.fileExists(firstPath), "the failed job must remain pending")
            assertFalse(storage.fileExists(secondPath), "the later job must still run")
            assertEquals(
                listOf(firstPath),
                db.attachmentCleanupDao().listAll().map { it.localPath },
                "only the failed job stays in the outbox",
            )
        }

    @Test
    fun `cancellation during cleanup keeps the pending job`() =
        runTest {
            val path =
                attachmentStorage()
                    .saveBytes("task-cancel-cleanup", "attachment-cancel", "c".encodeToByteArray(), "txt")
                    .getOrThrow()
            db.attachmentCleanupDao().insert(AttachmentCleanupEntity(localPath = path))
            val storage =
                object : AttachmentStorage(
                    fs = JvmFileSystem(),
                    dir = fixture.directory().absolutePath,
                ) {
                    override suspend fun deleteFile(path: String): Result<Boolean> =
                        throw CancellationException("cancelled before deleting $path")
                }

            assertFailsWith<CancellationException> {
                resetter(attachmentStorage = storage).resetContent()
            }

            assertTrue(storage.fileExists(path), "cancellation must not delete the file")
            assertEquals(
                listOf(path),
                db.attachmentCleanupDao().listAll().map { it.localPath },
                "cancellation must leave the durable cleanup job in place",
            )
        }

    @Test
    fun `a reused attachment path is not deleted by cleanup`() =
        runTest {
            val storage = attachmentStorage()
            val path = seedAttachmentFile(storage)
            db.attachmentDao().upsert(
                AttachmentEntity(
                    id = "attachment-reused",
                    taskId = "task-${bob.value}",
                    userId = bob.value,
                    type = "File",
                    localPath = path,
                    createdAt = 0L,
                    updatedAt = 0L,
                ),
            )

            resetter().resetContent()

            assertTrue(
                storage.fileExists(path),
                "a live attachment row that reuses the path owns the file",
            )
            assertTrue(
                db.attachmentCleanupDao().listAll().isEmpty(),
                "the cleanup journal must acknowledge the reused path",
            )
            assertEquals(
                listOf("attachment-reused"),
                db.attachmentDao().listAllForUser(bob.value).map { it.id },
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

                    override suspend fun deleteAllForUser(userId: UserId): Result<Int> =
                        Result.failure(IllegalStateException("the wipe failed"))
                }

            runCatching { resetter(taskRepository = failing, attachmentStorage = storage).resetContent() }

            assertTrue(
                storage.fileExists(path),
                "the transaction rolled back, so the profile is still there — and the file " +
                    "that belongs to it must be there too",
            )
            assertTrue(
                db.attachmentCleanupDao().listAll().isEmpty(),
                "the rollback must not commit a cleanup journal row",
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
            "profile_lifecycle_outbox" to { db.profileLifecycleOutboxDao().countForOwner(ownerId) > 0 },
            "profile_lifecycle_state" to { db.profileLifecycleStateDao().get(ownerId) != null },
            "profile_tombstone" to { db.profileTombstoneDao().countForOwner(ownerId) > 0 },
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

    /** One task of a profile, so a test can say "every task" and mean more than one. */
    private suspend fun seedTask(
        uid: String,
        id: String,
    ) {
        db.taskDao().upsert(
            TaskEntity(
                id = id,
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
    }

    private suspend fun seedTaskGraph(uid: String) {
        seedTask(uid, "task-$uid")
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
        seedProfileLifecycleTables(uid)
        db.calendarSyncStateDao().upsert(
            CalendarSyncStateEntity(
                userId = uid,
                provider = "google",
                calendarId = "primary",
            ),
        )
    }

    private suspend fun seedProfileLifecycleTables(uid: String) {
        db.profileLifecycleOutboxDao().insert(
            ProfileLifecycleOutboxEntity(
                operationId = "lifecycle-$uid",
                ownerId = ownerId,
                profileId = profileId,
                operation = "upsert",
                payload = "{}",
                createdAt = 0L,
            ),
        )
        db.profileLifecycleStateDao().insertIfAbsent(ProfileLifecycleStateEntity(ownerId = ownerId))
        db.profileTombstoneDao().upsert(
            ProfileTombstoneEntity(
                ownerId = ownerId,
                profileId = "deleted-$uid",
                deletedAt = 0L,
                lifecycleLsn = 1L,
            ),
        )
    }

    /**
     * The draft keys the editors write, expanded into the concrete keys a user
     * would have written.
     *
     * The section key is a prefix, because the section ids are not known ahead of
     * time, so several of them are written here: a clear that reaches one of them
     * and not the others is a clear that reached the prefix by luck.
     */
    private fun editorScenarioDraftKeys(): List<String> =
        TaskDraftKeys.EDITOR_RESTORE_PREFIXES.flatMap { prefix ->
            if (prefix == TaskDraftKeys.AGENDA_SECTION_PREFIX) {
                listOf("inbox", "today", "someday", "week-42").map { section ->
                    TaskDraftKeys.agendaSection(section)
                }
            } else {
                listOf(prefix)
            }
        }

    /**
     * Every declared draft key is taken by the profile reset.
     *
     * The declaration says which keys the editors write and what a reset does with
     * each of them. This test watches the reset rather than the list it was given:
     * a draft is written under every declared key, the reset runs, and every key
     * the declaration clears is empty afterwards.
     *
     * A key that the declaration does not clear survives — and that is the decision
     * the declaration makes, stated in one place.
     */
    @Test
    fun `every declared draft key is taken by the profile reset`(
        @TempDir dir: File,
    ) = runTest {
        val storeScope = CoroutineScope(SupervisorJob() + testScheduler)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(scope = storeScope) {
                    File(dir, "declared_drafts.preferences_pb")
                }
            val store = UserScopedDraftStore(currentUser, DataStoreDraftStore(dataStore))

            EditorDraftKey.entries.forEach { entry ->
                store.save(entry.key, leftoverDraft(), TaskDraft.serializer())
            }

            resetter(draftStore = store).resetContent()

            EditorDraftKey.entries.forEach { entry ->
                val left = store.load(entry.key, TaskDraft.serializer())
                if (entry.clearedOnProfileReset) {
                    assertNull(
                        left,
                        "the draft at ${entry.key} is the profile's content and the reset " +
                            "must take it with it",
                    )
                } else {
                    assertNotNull(
                        left,
                        "the declaration says the draft at ${entry.key} is not the profile's " +
                            "content, so the reset must leave it",
                    )
                }
            }
        } finally {
            storeScope.cancel()
        }
    }

    /** A draft with just enough content to be saved and read back. */
    private fun leftoverDraft(): TaskDraft = TaskDraft(title = FieldOwnedText.empty().seeded("leftover"))

    // ─── The resetter under test ────────────────────────────────────────────────

    private fun resetter(
        syncRepository: SyncRepository = FakeSyncRepository(),
        taskRepository: TaskRepository = taskRepo(syncRepository),
        tagsRepository: TagsRepository = tagsRepo(syncRepository),
        draftStore: DraftStore = FakeDraftStore(),
        attachmentStorage: AttachmentStorage = attachmentStorage(),
    ) = ProfileContentResetCoordinator(
        deps =
            ProfileResetDeps(
                taskRepository = taskRepository,
                notesRepository = notesRepo(syncRepository),
                projectsRepository = projectsRepo(syncRepository),
                savedAgendaViewsRepository =
                    SavedAgendaViewsRepositoryImpl(
                        agendaViewDao = db.agendaViewDao(),
                        currentUser = currentUser,
                        unitOfWork = RoomUnitOfWork(db),
                        clock = clock,
                    ),
                tagsRepository = tagsRepository,
                tagGroupRepository =
                    TagGroupRepositoryImpl(
                        tagGroupDao = db.tagGroupDao(),
                        inheritedTagGroupDao = db.projectInheritedTagGroupDao(),
                        projectDao = db.projectDao(),
                        tagDao = db.tagDao(),
                        clock = clock,
                        currentUser = currentUser,
                        syncRepository = syncRepository,
                        unitOfWork = FakeUnitOfWork(),
                    ),
                reminderDao = db.reminderDao(),
                projectReminderDao = db.projectReminderDao(),
                timeEntryDao = db.timeEntryDao(),
                savedSearchDao = db.savedSearchDao(),
                attachmentDao = db.attachmentDao(),
                attachmentCleanupDao = db.attachmentCleanupDao(),
                annotationDao = db.annotationDao(),
                proposalDao = db.proposalDao(),
                proposalItemDao = db.proposalItemDao(),
                calendarImportEventDao = db.calendarImportEventDao(),
                calendarSyncTaskMapDao = db.calendarSyncTaskMapDao(),
                googleEventShadowDao = db.googleEventShadowDao(),
                chatConversationDao = db.chatConversationDao(),
                chatMessageDao = db.chatMessageDao(),
                profileCleanupObligationDao = db.profileCleanupObligationDao(),
                attachmentStorage = attachmentStorage,
                // The real one, so that the reset's own transaction is a real
                // transaction: a fake would run the block without a transaction and
                // the rollback this test asks about could not happen.
                unitOfWork = RoomUnitOfWork(db),
            ),
        draftStore = draftStore,
        currentUser = currentUser,
        clock = clock,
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

    private fun taskRepo(syncRepository: SyncRepository = FakeSyncRepository()) =
        TaskRepositoryImpl(
            taskDao = db.taskDao(),
            textIndex = db.textIndex(currentUser),
            clock = clock,
            currentUser = currentUser,
            syncRepository = syncRepository,
            dependencyValidator = DependencyValidatorImpl(db.taskDao(), currentUser),
            unitOfWork = FakeUnitOfWork(),
        )

    private fun tagsRepo(syncRepository: SyncRepository = FakeSyncRepository()) =
        TagsRepositoryImpl(
            tagDao = db.tagDao(),
            clock = clock,
            currentUser = currentUser,
            syncRepository = syncRepository,
            unitOfWork = FakeUnitOfWork(),
        )

    private fun notesRepo(syncRepository: SyncRepository = FakeSyncRepository()) =
        NotesRepositoryImpl(
            noteDao = db.noteDao(),
            textIndex = db.textIndex(currentUser),
            clock = clock,
            currentUser = currentUser,
            syncRepository = syncRepository,
            unitOfWork = FakeUnitOfWork(),
        )

    private fun projectsRepo(syncRepository: SyncRepository = FakeSyncRepository()) =
        ProjectsRepositoryImpl(
            projectDao = db.projectDao(),
            inheritedTagGroupDao = db.projectInheritedTagGroupDao(),
            clock = clock,
            currentUser = currentUser,
            syncRepository = syncRepository,
            unitOfWork = FakeUnitOfWork(),
        )
}

/**
 * A draft store that refuses one prefix and delegates everything else.
 *
 * The reset's contract says the draft clears are separate `DataStore` edits and
 * are therefore not atomic: a failure halfway leaves the prefixes cleared so far
 * cleared, and the reset fails loudly.
 *
 * The refusal is the point — the store is asked to clear a prefix and says no.
 * The delegate behind it is the real store, so what the test reads back after the
 * failure is the state on disk: the prefixes before the failure are gone, the
 * failing one and the ones after it are still there.
 */
private class RefusingPrefixDraftStore(private val delegate: DraftStore, private val failOn: String) : DraftStore {
    override suspend fun <T> load(
        key: String,
        deserializer: DeserializationStrategy<T>,
    ): T? = delegate.load(key, deserializer)

    override suspend fun <T> save(
        key: String,
        value: T,
        serializer: SerializationStrategy<T>,
    ) = delegate.save(key, value, serializer)

    override suspend fun clear(key: String) = delegate.clear(key)

    override suspend fun clearPrefix(prefix: String) {
        if (prefix == failOn) throw DraftStoreUnavailable()
        delegate.clearPrefix(prefix)
    }

    override suspend fun clearPrefixForUser(
        userId: UserId,
        prefix: String,
    ) {
        if (prefix == failOn) throw DraftStoreUnavailable()
        delegate.clearPrefixForUser(userId, prefix)
    }
}

/**
 * The failure the draft store raises when it refuses a clear.
 *
 * A type of its own, so that the test can say what reached the caller without
 * reading the message: the wording of an exception is not a contract, and a test
 * that matched on it would break the day the message is reworded.
 */
private class DraftStoreUnavailable : RuntimeException("the draft store is down")

/** A filesystem failure with a type of its own, so the test can name what reached the caller. */
private class AttachmentDeleteUnavailable : RuntimeException("the attachment store is down")
