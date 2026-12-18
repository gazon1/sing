@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.repository

import com.singularity.todo.core.auth.CurrentUser
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.ids.ProposalId
import com.singularity.todo.core.ids.ProposalItemId
import com.singularity.todo.core.ids.TimeEntryId
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.feature.agenda.SavedAgendaViewId
import com.singularity.todo.feature.agenda.data.SavedAgendaViewsRepositoryImpl
import com.singularity.todo.feature.agenda.domain.model.SavedAgendaView
import com.singularity.todo.feature.archive.data.TaskDaoArchiveRepositoryImpl
import com.singularity.todo.feature.profile.Profile
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.profile.ProfileRepositoryCollaborators
import com.singularity.todo.feature.profile.ProfileRepositoryImpl
import com.singularity.todo.feature.proposals.data.ProposalRepositoryImpl
import com.singularity.todo.feature.proposals.domain.model.AiProposal
import com.singularity.todo.feature.proposals.domain.model.ProposalItem
import com.singularity.todo.feature.proposals.domain.model.ProposalItemKind
import com.singularity.todo.feature.proposals.domain.model.ProposalItemStatus
import com.singularity.todo.feature.proposals.domain.model.ProposalSource
import com.singularity.todo.feature.proposals.domain.model.ProposalTargetKind
import com.singularity.todo.feature.proposals.domain.model.TaskValue
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.timetracking.data.TimeTrackingRepositoryImpl
import com.singularity.todo.feature.timetracking.domain.TimeEntryKind
import com.singularity.todo.feature.timetracking.domain.TimeEntrySource
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * A write into a profile that is gone is refused, and a write into a profile
 * that is alive still lands.
 *
 * ## What this pins
 *
 * The write pipeline has two halves: the write may not name somebody else's
 * scope (the cross-user rule), and the scope it names has to still exist (the
 * stale-scope rule). The second half is the one this file carries, because it
 * is the one that can be forgotten: a writer that outlived the profile it holds
 * the identity of would otherwise leave a row in a namespace nobody reads and
 * no sync cycle ever pushes.
 *
 * The paths are the ones that name their own scope, because those are the ones
 * the cross-user rule does not cover: TimeTrackingRepositoryImpl creates a
 * row (both by starting an entry and by writing a manual one),
 * ProposalRepositoryImpl saves a proposal with its changes,
 * SavedAgendaViewsRepositoryImpl.duplicateForProfile is the one sanctioned
 * cross-profile write, and TaskDaoArchiveRepositoryImpl writes rows *and*
 * pushes them to the server.
 *
 * The audit these tests back is docs/architecture/write-pipeline-audit.md.
 *
 * ## Why a real database, and a real profile repository
 *
 * The guard and the row have to be one transaction, and a transaction is a
 * fact about the database. A fake unit of work would run the block without a
 * transaction, and the refusal this file claims would be the refusal of a fake
 * rather than of the pipeline.
 *
 * The *other* half of the same fact is the profile read: the guard answers
 * "is this scope alive?" by looking the profile row up. If that lookup went to
 * an in-memory fake while the write went to a real database, this file would
 * claim a transactional consistency it never exercised — the guard and the row
 * would be facts about two different databases. So the profile store here is
 * the real [ProfileRepositoryImpl] over the very same [AppDatabase] the write
 * uses, and the profile rows are written and deleted through it.
 */
@Tag("slow")
@Tag("slow:data")
class StaleWriteIsRefusedTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.inMemory()
    private lateinit var db: AppDatabase
    private lateinit var profiles: ProfileRepositoryImpl
    private lateinit var currentUser: ProfileAwareCurrentUser

    @BeforeTest
    fun setUp() =
        runTest {
            db = fixture.database()
            val testScope = this
            profiles =
                ProfileRepositoryImpl(
                    profileDao = db.profileDao(),
                    profileStateStore = null,
                    clock = FakeClock(),
                    scope = backgroundScope,
                    collaborators =
                        ProfileRepositoryCollaborators(
                            // The identity the profile's own document is queued for:
                            // a profile belongs to the account, so the row and the
                            // document are written under the account's scope.
                            currentUserProvider = { currentUser },
                            // A real transaction over the very same database: the
                            // profile's row and the document that describes it are
                            // one step, and a fake would not carry that.
                            unitOfWorkProvider = { RoomUnitOfWork(db) },
                            syncRepositoryProvider = { FakeSyncRepository(testScope) },
                        ),
                )
            currentUser = currentUserIn(LIVE_SCOPE, backgroundScope)
            // The live profile exists as a row, written through the real repository.
            profiles.create(profile(LIVE_PROFILE, "Work")).getOrThrow()
            // The gone profile existed and was deleted: its row is not there any
            // more, and it is the very same table the guard reads.
            db.profileDao().upsert(profileEntity(GONE_PROFILE))
            db.profileDao().deleteById(GONE_PROFILE)
        }

    @Test
    fun `the profile store the guard reads is the database the write uses`() =
        runTest {
            assertNotNull(
                profiles.get(ProfileId.fromString(LIVE_PROFILE)),
                "the live profile is a row of this database",
            )
            assertNull(
                profiles.get(ProfileId.fromString(GONE_PROFILE)),
                "the gone profile has no row of this database",
            )
            assertNull(
                db.profileDao().getById(GONE_PROFILE),
                "and the very dao the guard reads agrees",
            )
        }

    @Test
    fun `a new row in a profile that is gone is refused`() =
        runTest {
            val repo =
                TimeTrackingRepositoryImpl(
                    dao = db.timeEntryDao(),
                    clock = FakeClock(),
                    currentUser = currentUserIn(GONE_SCOPE, backgroundScope),
                    unitOfWork = RoomUnitOfWork(db),
                )

            val result =
                repo.startEntry(
                    taskId = TaskId("task-1"),
                    userId = GONE_SCOPE,
                    kind = TimeEntryKind.Work,
                    source = TimeEntrySource.Manual,
                )

            assertIs<ProfileScopeGoneException>(result.exceptionOrNull())
            assertNull(
                db.timeEntryDao().getOpenEntry(GONE_SCOPE.value),
                "a refused write leaves no row behind",
            )
            assertEquals(
                0,
                db.syncOutboxDao().countForOwner(ACCOUNT.value),
                "a refused write leaves no patch in the queue",
            )
        }

    @Test
    fun `a new row in a profile that is alive still lands`() =
        runTest {
            val repo =
                TimeTrackingRepositoryImpl(
                    dao = db.timeEntryDao(),
                    clock = FakeClock(),
                    currentUser = currentUserIn(LIVE_SCOPE, backgroundScope),
                    unitOfWork = RoomUnitOfWork(db),
                )

            val result =
                repo.startEntry(
                    taskId = TaskId("task-1"),
                    userId = LIVE_SCOPE,
                    kind = TimeEntryKind.Work,
                    source = TimeEntrySource.Manual,
                )

            assertTrue(result.isSuccess, "the write failed: " + result.exceptionOrNull())
            assertNotNull(db.timeEntryDao().getOpenEntry(LIVE_SCOPE.value))
        }

    @Test
    fun `a manual entry in a profile that is gone is refused`() =
        runTest {
            val repo =
                TimeTrackingRepositoryImpl(
                    dao = db.timeEntryDao(),
                    clock = FakeClock(),
                    currentUser = currentUserIn(GONE_SCOPE, backgroundScope),
                    unitOfWork = RoomUnitOfWork(db),
                )
            val entryId = TimeEntryId("entry-manual-gone")

            val result =
                repo.createManualEntry(
                    taskId = TaskId("task-1"),
                    userId = GONE_SCOPE,
                    startedAt = 0L,
                    endedAt = 60_000L,
                    kind = TimeEntryKind.Work,
                    note = null,
                    source = TimeEntrySource.Manual,
                    id = entryId,
                )

            assertIs<ProfileScopeGoneException>(result.exceptionOrNull())
            assertNull(
                db.timeEntryDao().getByIdForUser(entryId.value, GONE_SCOPE.value),
                "a refused manual entry leaves no row behind",
            )
            assertEquals(
                0,
                db.syncOutboxDao().countForOwner(ACCOUNT.value),
                "a refused manual entry leaves no patch in the queue",
            )
        }

    @Test
    fun `a manual entry in a profile that is alive lands`() =
        runTest {
            val repo =
                TimeTrackingRepositoryImpl(
                    dao = db.timeEntryDao(),
                    clock = FakeClock(),
                    currentUser = currentUserIn(LIVE_SCOPE, backgroundScope),
                    unitOfWork = RoomUnitOfWork(db),
                )
            val entryId = TimeEntryId("entry-manual-live")

            val result =
                repo.createManualEntry(
                    taskId = TaskId("task-1"),
                    userId = LIVE_SCOPE,
                    startedAt = 0L,
                    endedAt = 60_000L,
                    kind = TimeEntryKind.Work,
                    note = "wrote it down by hand",
                    source = TimeEntrySource.Manual,
                    id = entryId,
                )

            assertTrue(result.isSuccess, "the write failed: " + result.exceptionOrNull())
            assertNotNull(
                db.timeEntryDao().getByIdForUser(entryId.value, LIVE_SCOPE.value),
                "the entry is in the profile's own namespace",
            )
        }

    @Test
    fun `a proposal in a profile that is gone is refused`() =
        runTest {
            val repo = proposalsRepository(backgroundScope)
            val proposal = proposal(GONE_SCOPE)

            val result = repo.save(proposal)

            assertIs<ProfileScopeGoneException>(result.exceptionOrNull())
            assertNull(
                db.proposalDao().getProposal(proposal.id.value),
                "a refused proposal leaves no row behind",
            )
            assertTrue(
                db.proposalItemDao().getItemsForProposal(proposal.id.value).isEmpty(),
                "a refused proposal leaves no change behind",
            )
            assertEquals(
                0,
                db.syncOutboxDao().countForOwner(ACCOUNT.value),
                "a refused proposal leaves no patch in the queue",
            )
        }

    @Test
    fun `a proposal in a profile that is alive lands`() =
        runTest {
            val repo = proposalsRepository(backgroundScope)
            val proposal = proposal(LIVE_SCOPE)

            val result = repo.save(proposal)

            assertTrue(result.isSuccess, "the write failed: " + result.exceptionOrNull())
            assertNotNull(
                db.proposalDao().getProposal(proposal.id.value),
                "the proposal is in the profile's own namespace",
            )
            assertEquals(
                1,
                db.proposalItemDao().getItemsForProposal(proposal.id.value).size,
                "and so is the change it carries",
            )
        }

    @Test
    fun `the sanctioned cross-profile copy is refused when the target profile is gone`() =
        runTest {
            val repo = agendaViewsRepository(backgroundScope)

            val result = repo.duplicateForProfile(view(), GONE_SCOPE.value)

            assertIs<ProfileScopeGoneException>(result.exceptionOrNull())
            assertTrue(
                db.agendaViewDao().listAllForUser(GONE_SCOPE.value).isEmpty(),
                "a refused copy leaves no row in the target profile",
            )
            assertEquals(
                0,
                db.syncOutboxDao().countForOwner(ACCOUNT.value),
                "a refused copy leaves no patch in the queue",
            )
        }

    @Test
    fun `the sanctioned cross-profile copy lands in a target profile that is alive`() =
        runTest {
            val repo = agendaViewsRepository(backgroundScope)

            val result = repo.duplicateForProfile(view(), LIVE_SCOPE.value)

            assertTrue(result.isSuccess, "the copy failed: " + result.exceptionOrNull())
            assertEquals(1, db.agendaViewDao().listAllForUser(LIVE_SCOPE.value).size)
        }

    @Test
    fun `the archive of a profile that is gone changes no row and enqueues nothing`() =
        runTest {
            val sync = FakeSyncRepository(this)
            val repo =
                TaskDaoArchiveRepositoryImpl(
                    taskDao = db.taskDao(),
                    clock = FakeClock(),
                    currentUser = currentUserIn(GONE_SCOPE, backgroundScope),
                    syncRepository = sync,
                    unitOfWork = RoomUnitOfWork(db),
                )
            db.taskDao().upsert(task("task-1", GONE_SCOPE.value))

            val result = repo.archiveCompletedTasks()

            assertIs<ProfileScopeGoneException>(result.exceptionOrNull())
            assertNull(db.taskDao().getById("task-1")?.archivedAt)
            assertTrue(sync.enqueuedEntities.isEmpty(), "a refused archive pushes nothing")
            assertEquals(
                0,
                db.syncOutboxDao().countForOwner(ACCOUNT.value),
                "a refused archive leaves no patch in the queue",
            )
        }

    @Test
    fun `the archive of a profile that is alive archives the rows and enqueues them`() =
        runTest {
            val sync = FakeSyncRepository(this)
            val repo =
                TaskDaoArchiveRepositoryImpl(
                    taskDao = db.taskDao(),
                    clock = FakeClock(),
                    currentUser = currentUserIn(LIVE_SCOPE, backgroundScope),
                    syncRepository = sync,
                    unitOfWork = RoomUnitOfWork(db),
                )
            db.taskDao().upsert(task("task-1", LIVE_SCOPE.value))

            val result = repo.archiveCompletedTasks()

            assertTrue(result.isSuccess, "the archive failed: " + result.exceptionOrNull())
            assertEquals(1, result.getOrThrow(), "one completed task was archived")
            assertNotNull(
                db.taskDao().getById("task-1")?.archivedAt,
                "the row is archived in the profile's own namespace",
            )
            assertEquals(
                1,
                sync.enqueuedEntities.size,
                "and the archived row is queued for the server",
            )
        }

    // ─── The pieces under test ─────────────────────────────────────────────────

    /** The saved view the copy is made from. */
    private fun view() =
        SavedAgendaView(
            id = SavedAgendaViewId.fromString("view-1"),
            userId = LIVE_SCOPE,
            name = "View",
            sectionsJson = "[]",
            createdAt = Instant.fromEpochMilliseconds(0),
            updatedAt = Instant.fromEpochMilliseconds(0),
        )

    /** The agenda views repository, bound to the real database. */
    private fun agendaViewsRepository(scope: CoroutineScope) =
        SavedAgendaViewsRepositoryImpl(
            agendaViewDao = db.agendaViewDao(),
            currentUser = currentUserIn(LIVE_SCOPE, scope),
            unitOfWork = RoomUnitOfWork(db),
            clock = FakeClock(),
        )

    /** The proposals repository, bound to the real database. */
    private fun proposalsRepository(scope: CoroutineScope) =
        ProposalRepositoryImpl(
            dao = db.proposalDao(),
            items = db.proposalItemDao(),
            clock = FakeClock(),
            currentUser = currentUserIn(LIVE_SCOPE, scope),
            unitOfWork = RoomUnitOfWork(db),
        )

    /** A proposal with one change, for the proposal save to refuse or to land. */
    private fun proposal(owner: UserId): AiProposal {
        val proposalId = ProposalId("proposal-1")
        return AiProposal(
            id = proposalId,
            targetKind = ProposalTargetKind.Task,
            targetId = "task-1",
            userId = owner,
            source = ProposalSource.Agent,
            createdAt = Instant.fromEpochMilliseconds(0),
            updatedAt = Instant.fromEpochMilliseconds(0),
            items =
                listOf(
                    ProposalItem(
                        id = ProposalItemId("proposal-item-1"),
                        proposalId = proposalId,
                        kind = ProposalItemKind.SetTaskField(TaskValue.Title("Buy milk")),
                        targetId = "task-1",
                        humanSummary = "Set the title to «Buy milk»",
                        status = ProposalItemStatus.Pending,
                        fingerprint = "fingerprint-1",
                    ),
                ),
        )
    }

    /** A profile of the store, as the domain sees it. */
    private fun profile(
        id: String,
        name: String,
    ) = Profile(
        id = ProfileId.fromString(id),
        name = name,
        emoji = "W",
        colorIdx = 1,
        isDefault = false,
        createdAt = Instant.fromEpochMilliseconds(0),
        updatedAt = Instant.fromEpochMilliseconds(0),
    )

    /** The same profile as the database holds it. */
    private fun profileEntity(id: String) =
        ProfileEntity(
            id = id,
            name = "Gone",
            emoji = "G",
            colorIdx = 2,
            isDefault = false,
            createdAt = 0L,
            updatedAt = 0L,
            userId = ACCOUNT.value,
        )

    /** A completed task, for the archive to find. */
    private fun task(
        id: String,
        uid: String,
    ) = TaskEntity(
        id = id,
        title = "T",
        description = null,
        projectId = null,
        dueDate = null,
        dueTime = null,
        startDate = null,
        startTime = null,
        endDate = null,
        endTime = null,
        accentColor = null,
        emoji = null,
        completedAt = 1L,
        someday = false,
        archivedAt = null,
        isPinned = false,
        createdAt = 0L,
        updatedAt = 0L,
        userId = uid,
    )

    /**
     * A current user whose identity is fixed and whose scope-alive check is the
     * real one: the profile row of this database decides, not a flag in the test.
     */
    private fun currentUserIn(
        scopedUserId: UserId,
        scope: CoroutineScope,
    ): ProfileAwareCurrentUser =
        object : ProfileAwareCurrentUser(
            CurrentUser(FakeAuthRepository(Session.Anonymous(ACCOUNT)), scope),
            profiles,
            scope,
        ) {
            override val scopedUserId: StateFlow<UserId> = MutableStateFlow(scopedUserId)
        }

    private companion object {
        /** The account that owns the profiles. */
        val ACCOUNT = UserId("account-a")

        /** A profile that exists. */
        const val LIVE_PROFILE = "work"

        /** A profile that was deleted: its row is not there any more. */
        const val GONE_PROFILE = "gone"

        /** The scope of the live profile. */
        val LIVE_SCOPE = UserId(LIVE_PROFILE + "/" + ACCOUNT.value)

        /** The scope of the profile that is gone. */
        val GONE_SCOPE = UserId(GONE_PROFILE + "/" + ACCOUNT.value)
    }
}
