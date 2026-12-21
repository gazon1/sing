package com.singularity.todo.feature.profile

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.core.sync.SyncOutboxDao
import com.singularity.todo.core.sync.SyncOutboxEntity
import com.singularity.todo.core.sync.SyncRepository
import com.singularity.todo.core.wipe.ContentResetResult
import com.singularity.todo.core.wipe.ContentResetter
import com.singularity.todo.feature.profile.domain.port.ProfileDeleteOutcome
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The guarded delete: a profile goes only while its queue holds what the user was shown.
 *
 * ## Why the check is not a second count in the ViewModel
 *
 * A count that is read in the ViewModel and a delete that happens later are two
 * moments, and a change that is queued between them is a change nobody warned
 * about. So the count and the delete are one step: they share a transaction, and
 * the transaction is what makes them one step rather than two that happen to
 * be near each other.
 *
 * These tests run against a real Room database, because the guarantee they
 * check is a property of the database and not of the repository's arithmetic:
 * a fake queue and a fake transaction could not tell a guarded delete from an
 * unguarded one.
 */
@Tag("fast")
class ProfileRepositoryGuardedDeleteTest {
    @Test
    fun `a queue that is not empty refuses the delete and keeps the profile`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                database.syncOutboxDao().insert(outbox("patch-1"))
                val repository = repository(database)

                val outcome = repository.deleteWithUnsentChanges(ProfileId.fromString(WORK), 0)

                assertEquals(
                    ProfileDeleteOutcome.UnsentChangesChanged(1),
                    outcome.getOrThrow(),
                    "the queue that moved is reported, not acted upon",
                )
                assertNotNull(
                    database.profileDao().getById(WORK),
                    "the profile is still there",
                )
            }
        }

    @Test
    fun `a queue that holds what the caller was shown lets the delete through`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                database.syncOutboxDao().insert(outbox("patch-1"))
                val repository = repository(database)

                val outcome = repository.deleteWithUnsentChanges(ProfileId.fromString(WORK), 1)

                assertEquals(
                    ProfileDeleteOutcome.Deleted,
                    outcome.getOrThrow(),
                    "the queue holds what the user was shown, so the delete goes",
                )
                assertNull(
                    database.profileDao().getById(WORK),
                    "the profile is gone",
                )
            }
        }

    @Test
    fun `the generic delete refuses a profile whose queue is not empty`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                database.syncOutboxDao().insert(outbox("patch-1"))
                val repository = repository(database)

                val result = repository.delete(ProfileId.fromString(WORK))

                assertTrue(result.isFailure, "the plain delete does not delete behind the user's back")
                assertNotNull(
                    database.profileDao().getById(WORK),
                    "the profile is still there",
                )
            }
        }

    @Test
    fun `a repository without a transaction cannot delete and says so`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                val repository = repository(database, unitOfWorkProvider = { null })

                val failure = repository.deleteWithUnsentChanges(ProfileId.fromString(WORK), 0).exceptionOrNull()

                assertNotNull(failure, "a delete without a transaction does not happen")
                assertTrue(
                    failure.message?.contains("unit of work") == true,
                    "the failure must say what was missing: ${failure.message}",
                )
                assertNotNull(
                    database.profileDao().getById(WORK),
                    "the profile is still there",
                )
            }
        }

    @Test
    fun `a repository without a queue cannot delete and says so`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                val repository = repository(database, syncOutboxDaoProvider = { null })

                val failure = repository.deleteWithUnsentChanges(ProfileId.fromString(WORK), 0).exceptionOrNull()

                assertNotNull(failure, "a delete without a queue to check does not happen")
                assertTrue(
                    failure.message?.contains("queue") == true,
                    "the failure must say what was missing: ${failure.message}",
                )
                assertNotNull(
                    database.profileDao().getById(WORK),
                    "the profile is still there",
                )
            }
        }

    @Test
    fun `a repository without a current user cannot delete and says so`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                val repository = repository(database, currentUserProvider = { null })

                val failure = repository.deleteWithUnsentChanges(ProfileId.fromString(WORK), 0).exceptionOrNull()

                assertNotNull(failure, "a delete without an owner to scope the queue by does not happen")
                assertTrue(
                    failure.message?.contains("user") == true,
                    "the failure must say what was missing: ${failure.message}",
                )
                assertNotNull(
                    database.profileDao().getById(WORK),
                    "the profile is still there",
                )
            }
        }

    /**
     * The default profile is not deleted through the repository.
     *
     * The switcher hides the delete button for the default profile, but a screen
     * is not a guarantee: the rule has to hold for every caller — the button, a
     * deep link, another feature, a test. The default profile is the account's own
     * namespace, so deleting it would empty the account itself.
     */
    @Test
    fun `the default profile is not deleted through the repository`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                val repository = repository(database)

                val outcome = repository.deleteWithUnsentChanges(ProfileId.fromString(DEFAULT_PROFILE), 0)

                assertTrue(outcome.isFailure, "the default profile is not deleted behind the screen's back")
                assertTrue(
                    outcome.exceptionOrNull()?.message?.contains("default") == true,
                    "the refusal says which profile it is about: ${outcome.exceptionOrNull()?.message}",
                )
                assertNotNull(
                    database.profileDao().getById(DEFAULT_PROFILE),
                    "the default profile is still there",
                )
            }
        }

    /**
     * A refused delete of the default profile touches nothing else.
     *
     * The refusal happens inside the transaction that owns the delete, so no wipe
     * runs: the other profile and its rows are still there, and the queue of the
     * profile that was not deleted is untouched.
     */
    @Test
    fun `a refused delete of the default profile leaves the other profiles alone`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                database.syncOutboxDao().insert(outbox("patch-1"))
                val events = Collections.synchronizedList(mutableListOf<String>())
                val repository =
                    repository(
                        database,
                        contentResetterProvider = { RecordingResetter(events) },
                    )

                val outcome = repository.deleteWithUnsentChanges(ProfileId.fromString(DEFAULT_PROFILE), 0)

                assertTrue(outcome.isFailure, "the delete is refused")
                assertTrue(
                    events.isEmpty(),
                    "a refused delete wipes nothing: $events",
                )
                assertNotNull(
                    database.profileDao().getById(DEFAULT_PROFILE),
                    "the default profile is still there",
                )
                assertNotNull(
                    database.profileDao().getById(WORK),
                    "the other profile is untouched",
                )
                assertEquals(
                    1,
                    database.syncOutboxDao().countForScope(ACCOUNT, WORK),
                    "the queue of the profile that was not deleted is untouched",
                )
            }
        }

    /**
     * The plain delete refuses the default profile too.
     *
     * The generic delete is the safe default, and the default profile is the one
     * profile whose deletion is never safe — whichever entry point asks.
     */
    @Test
    fun `the plain delete refuses the default profile`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                val repository = repository(database)

                val result = repository.delete(ProfileId.fromString(DEFAULT_PROFILE))

                assertTrue(result.isFailure, "the plain delete does not delete the default profile")
                assertNotNull(
                    database.profileDao().getById(DEFAULT_PROFILE),
                    "the default profile is still there",
                )
            }
        }

    /**
     * A change that is queued while the delete counts cannot slip into the delete.
     *
     * The count and the delete share one transaction, so a change that another
     * writer commits *before* the delete's own write is either counted by it or
     * makes that write fail - a delete that reported success after such a change
     * landed is the defect this test exists for.
     *
     * The two writers are two connections over one file: the delete holds the
     * transaction, the insert waits for the database to let it write, and the
     * order of the two events is what the assertion reads.
     */
    @Test
    fun `a change queued while the delete counts cannot slip into the delete`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                val other = fixture.reopen()
                val events = Collections.synchronizedList(mutableListOf<String>())
                val countEntered = CompletableDeferred<Unit>()
                val countGate = CompletableDeferred<Unit>()
                val repository =
                    repository(
                        database,
                        syncOutboxDaoProvider = {
                            GatedCountDao(database.syncOutboxDao(), countEntered, countGate)
                        },
                        contentResetterProvider = { RecordingResetter(events) },
                    )

                val deleting = async { repository.deleteWithUnsentChanges(ProfileId.fromString(WORK), 0) }
                countEntered.await()
                // The other writer queues a change while the delete is counting.
                val inserting =
                    async {
                        other.syncOutboxDao().insert(outbox("patch-2"))
                        events.add("insert")
                    }
                countGate.complete(Unit)

                val outcome = deleting.await().getOrThrow()
                inserting.await()

                val insertBefore = events.indexOf("insert")
                val writeBefore = events.indexOf("wipe")
                assertFalse(
                    insertBefore >= 0 && writeBefore >= 0 && insertBefore < writeBefore &&
                        outcome is ProfileDeleteOutcome.Deleted,
                    "a change that was committed before the delete's own write cannot be " +
                        "deleted with the profile: the outcome was $outcome, events $events",
                )
            }
        }

    /** The fixture the tests run against: a real database in a file of its own. */
    private suspend fun TestScope.withFixture(block: suspend (DatabaseTestFixture) -> Unit) {
        val fixture = DatabaseTestFixture.onDisk()
        try {
            block(fixture)
        } finally {
            fixture.close()
        }
    }

    /** The repository under test, over the fixture's database. */
    private fun TestScope.repository(
        database: AppDatabase,
        currentUserProvider: () -> ProfileAwareCurrentUser? = {
            FakeProfileAwareCurrentUser(
                initialUserId = UserId.fromString(ACCOUNT),
            )
        },
        syncOutboxDaoProvider: () -> SyncOutboxDao? = { database.syncOutboxDao() },
        unitOfWorkProvider: () -> UnitOfWork? = { RoomUnitOfWork(database) },
        // The queue the deleted profile's tombstone is written to: a profile that is
        // deleted locally and never announced is a profile the other devices keep.
        syncRepositoryProvider: () -> SyncRepository? = { FakeSyncRepository(this) },
        contentResetterProvider: () -> ContentResetter? = { null },
    ): ProfileRepositoryImpl =
        ProfileRepositoryImpl(
            profileDao = database.profileDao(),
            profileStateStore = null,
            clock = FakeClock(),
            scope = backgroundScope,
            collaborators =
                ProfileRepositoryCollaborators(
                    contentResetterProvider = contentResetterProvider,
                    currentUserProvider = currentUserProvider,
                    syncOutboxDaoProvider = syncOutboxDaoProvider,
                    unitOfWorkProvider = unitOfWorkProvider,
                    syncRepositoryProvider = syncRepositoryProvider,
                ),
        )

    /** The two profiles a delete needs: the one it removes and the one it keeps. */
    private suspend fun seedProfiles(database: AppDatabase) {
        database.profileDao().upsert(
            ProfileEntity(
                id = DEFAULT_PROFILE,
                name = "Default",
                emoji = "HOME",
                colorIdx = 0,
                isDefault = true,
                createdAt = 0L,
                updatedAt = 0L,
                userId = ACCOUNT,
            ),
        )
        database.profileDao().upsert(
            ProfileEntity(
                id = WORK,
                name = "Work",
                emoji = "CASE",
                colorIdx = 1,
                isDefault = false,
                createdAt = 1L,
                updatedAt = 1L,
                userId = ACCOUNT,
            ),
        )
    }

    /** One queued patch of the profile under test. */
    private fun outbox(patchId: String): SyncOutboxEntity =
        SyncOutboxEntity(
            patchId = patchId,
            ownerId = ACCOUNT,
            profileId = WORK,
            entityId = "task-$patchId",
            entityType = "task",
            payload = "{}",
            createdAt = 0L,
        )

    /**
     * A queue whose count waits for a signal.
     *
     * The gate is what makes the test deterministic: the count is inside the
     * delete's transaction, and the other writer's insert is made while it is
     * there.
     */
    private class GatedCountDao(
        private val delegate: SyncOutboxDao,
        private val entered: CompletableDeferred<Unit>,
        private val gate: CompletableDeferred<Unit>,
    ) : SyncOutboxDao by delegate {
        override suspend fun countForScope(
            ownerId: String,
            profileId: String,
        ): Int {
            entered.complete(Unit)
            gate.await()
            return delegate.countForScope(ownerId, profileId)
        }
    }

    /** A resetter that says when the delete's own write began. */
    private class RecordingResetter(private val events: MutableList<String>) : ContentResetter {
        override suspend fun resetContent(afterCommit: ((suspend () -> Unit) -> Unit)?): ContentResetResult {
            events.add("wipe")
            return ContentResetResult(emptyList())
        }
    }

    private companion object {
        const val ACCOUNT = "account-a"
        const val DEFAULT_PROFILE = "default"
        const val WORK = "work"
    }
}
