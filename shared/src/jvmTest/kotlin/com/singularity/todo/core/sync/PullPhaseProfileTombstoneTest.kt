package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.sync.work.FakeHlcFactory
import com.singularity.todo.feature.profile.Profile
import com.singularity.todo.feature.profile.ProfileDocument
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.profile.ProfileRepositoryCollaborators
import com.singularity.todo.feature.profile.ProfileRepositoryImpl
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Instant

/**
 * The pull cursor and the remote profile tombstone.
 *
 * ## What is at stake
 *
 * A profile is a namespace: the server's word that it is gone takes the profile
 * row and the content under it. The removal of a namespace is a transaction, and
 * a process that has no transaction cannot do it - the row would go and the
 * content would stay, under a namespace nobody can reach.
 *
 * That is the repository's own guarantee, and it is proved there. What this test
 * asks is the question that follows it: what does the pull do with a tombstone
 * it could not apply? A pull that consumed the event anyway would move the
 * cursor past the only event that would ever delete the profile, and the
 * profile would stay on this device forever with nothing left to say so.
 *
 * So the contract this test pins is:
 *
 * - the tombstone is a failure to apply, not a failure to deliver - the pull
 *   reports PhaseResult.Failed and holds the cursor where it was;
 * - the profile row and the content under it are untouched;
 * - the next pull is offered the same tombstone again, because the cursor did
 *   not move past it.
 *
 * The event travels the way it travels in production: a profile document in the
 * account scope whose own deletedAt is the tombstone. The handler is the one
 * production registers - PullEventHandler over SyncDocumentWriter - and the
 * repository behind it is the real one, with the transaction it cannot get.
 *
 * @see ProfileDocumentTravelsTest for the repository's own half of this contract.
 */
@Tag("fast")
class PullPhaseProfileTombstoneTest {
    @Test
    fun `a remote profile tombstone that cannot be applied holds the cursor and is offered again`() =
        runTest {
            val fixture = DatabaseTestFixture.inMemory()
            try {
                val database = fixture.database()
                seedProfile(database)
                seedContent(database)

                var offered = 0
                val api = FakeSyncApiClient(pullEvents = listOf(tombstoneEvent()))
                val stateRepo = FakeSyncStateRepository()
                val phaseScope = testScope(this)
                val phase = phase(database, api, stateRepo, phaseScope) { offered++ }

                val result = phase.pull(SCOPE, sinceLsn = stateRepo.lastLsn(SCOPE))
                advanceUntilIdle()

                assertStalled(result)
                assertEquals(
                    0L,
                    stateRepo.lastLsn(SCOPE),
                    "the cursor must not move past a tombstone that was not applied",
                )
                assertProfileIntact(database)
                assertEquals(1, offered, "the tombstone was offered once")

                // The retry starts from the persisted cursor, the way the caller
                // reads it. A cursor that had moved past the tombstone would ask
                // the feed from 42 and be offered nothing - and the tombstone
                // would be gone for good. A failure to apply is not a delivery.
                val second = phase.pull(SCOPE, sinceLsn = stateRepo.lastLsn(SCOPE))
                advanceUntilIdle()

                assertStalled(second)
                assertEquals(0L, stateRepo.lastLsn(SCOPE), "the cursor still does not move")
                assertEquals(2, offered, "the same tombstone is offered again")
                assertEquals(
                    listOf(0L, 0L),
                    api.pullCalls.map { it.second },
                    "both pulls asked the feed from the position the cursor was left at",
                )
                assertProfileIntact(database)
                phaseScope.close()
            } finally {
                fixture.close()
            }
        }

    /**
     * The pull phase under test: the real handler, the real writer and the real
     * repository - the only thing that is not real is the transaction the
     * repository cannot get.
     */
    private fun phase(
        database: AppDatabase,
        api: FakeSyncApiClient,
        stateRepo: FakeSyncStateRepository,
        phaseScope: AutoCloseableCoroutineScope,
        onOffer: () -> Unit,
    ): PullPhase {
        val repository =
            ProfileRepositoryImpl(
                profileDao = database.profileDao(),
                profileStateStore = null,
                clock = FakeClock(),
                scope = phaseScope,
                collaborators =
                    ProfileRepositoryCollaborators(
                        currentUserProvider = {
                            FakeProfileAwareCurrentUser(initialUserId = UserId.fromString(ACCOUNT))
                        },
                        // The process that cannot do the removal in one transaction:
                        // the deletion fails before it touches anything.
                        unitOfWorkProvider = { null },
                    ),
            )
        val state =
            SyncEngineState(
                Logger.withTag("PullPhaseProfileTombstoneTest"),
                NoOpCrashReportingPort(),
            )
        val writer = fakeSyncDocumentWriter(profiles = repository)
        val pullEventHandler = PullEventHandler(writer)
        val handlers =
            mapOf(
                DocType.Profile to
                    EntityApply { event ->
                        onOffer()
                        pullEventHandler.handleEvent(event) { data ->
                            writer.upsert(DocType.Profile, data)
                        }
                    },
            )
        return PullPhase(
            api = api,
            authRepository =
                FakeSyncAuthRepository(
                    Session.SignedIn(UserId.fromString(ACCOUNT), "t@x.com", "access", "refresh"),
                ),
            stateRepository = stateRepo,
            clock = MutableClock(),
            scopeProvider = FakeSyncScopeProvider(SCOPE),
            phases = state.phases,
            getHandlers = { handlers },
            scope = phaseScope,
            hlcFactory = FakeHlcFactory(),
            deadLetterDao = FakeSyncDeadLetterDao(),
            shadowDao = FakeSyncShadowDao(),
        )
    }

    /** The pull says the event could not be applied, and stops there. */
    private fun assertStalled(result: PhaseResult<PullSummary>) {
        val failed = assertIs<PhaseResult.Failed<PullSummary>>(result)
        assertEquals(
            "sync.pull_stalled",
            (failed.error as? AppError.Persistence)?.code,
            "a tombstone that could not be applied stops the pull",
        )
    }

    /** The profile and the content under it are both still there. */
    private suspend fun assertProfileIntact(database: AppDatabase) {
        assertNotNull(
            database.profileDao().getById(WORK),
            "the profile row is intact: the removal never happened",
        )
        assertNotNull(
            database.taskDao().getByIdForUser("task-1", SCOPED_WORK),
            "the content under the profile is intact too",
        )
    }

    /** The tombstone as it travels: a profile document in the account scope. */
    private fun tombstoneEvent(): SyncEvent =
        syncEvent {
            serverLsn = TOMBSTONE_LSN
            entityId = WORK
            entityType = DocType.Profile
            eventType = SyncEventType.UPDATED
            // The account scope: a profile belongs to the account, not to the
            // profile this device happens to be working in.
            profileId = ""
            data =
                ProfileDocument
                    .tombstoneOf(
                        profile =
                            Profile(
                                id = ProfileId(WORK),
                                name = "Work",
                                emoji = "CASE",
                                colorIdx = 1,
                                isDefault = false,
                                createdAt = Instant.fromEpochMilliseconds(0),
                                updatedAt = Instant.fromEpochMilliseconds(0),
                            ),
                        owner = UserId.fromString(ACCOUNT),
                        deletedAt = Instant.fromEpochMilliseconds(1_000),
                    ).toJson()
        }

    /** The profile the tombstone is about. */
    private suspend fun seedProfile(database: AppDatabase) {
        database.profileDao().upsert(
            ProfileEntity(
                id = WORK,
                name = "Work",
                emoji = "CASE",
                colorIdx = 1,
                isDefault = false,
                createdAt = 0L,
                updatedAt = 0L,
                userId = ACCOUNT,
            ),
        )
    }

    /** The content under the profile: what a half-done removal would strand. */
    private suspend fun seedContent(database: AppDatabase) {
        database.taskDao().upsert(
            TaskEntity(
                id = "task-1",
                title = "Task",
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
                completedAt = null,
                archivedAt = null,
                createdAt = 0L,
                updatedAt = 0L,
                userId = SCOPED_WORK,
            ),
        )
    }

    private companion object {
        const val ACCOUNT = "account-a"
        const val WORK = "work"
        const val SCOPED_WORK = "$WORK/$ACCOUNT"
        const val TOMBSTONE_LSN = 42L
        val SCOPE = SyncScope(ownerId = ACCOUNT, profileId = WORK)
    }
}
