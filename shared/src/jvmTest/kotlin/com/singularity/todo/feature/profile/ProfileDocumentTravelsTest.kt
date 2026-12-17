package com.singularity.todo.feature.profile

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.ProfileDao
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.core.sync.SyncScope
import com.singularity.todo.core.wipe.ContentResetResult
import com.singularity.todo.core.wipe.ContentResetter
import com.singularity.todo.feature.profile.domain.port.ProfileDeleteOutcome
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The profile's document: the queue it is written to, and what it says.
 *
 * ## What is at stake
 *
 * A profile used to be the one part of an account that did not travel: the
 * server's profile table was a channel that only ever **added**, so a profile
 * deleted on one device was created again by the next pull of the other. The
 * deletion needs somewhere to live, and the place every other deletion lives
 * is the document.
 *
 * Two things have to hold of that document, and neither of them is about the
 * profile:
 *
 * - **it is queued in the account scope** — the profile list is one list per
 *   account, and a device working in `work` still has to learn that `home` was
 *   deleted. The scope whose profile id is empty is that scope;
 * - **its tombstone is the document's own `deletedAt`** — the server merges per
 *   field, and a deletion sent as a flag the server does not read is a
 *   deletion the server refuses.
 *
 * The default profile is the third thing, and it is a **non**-case: it is a
 * per-device sentinel with a fixed id, it does not travel, and a queue that
 * carried it would tell the other devices about a profile that is theirs.
 *
 * See ADR `2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope`.
 */
@Tag("fast")
class ProfileDocumentTravelsTest {
    @Test
    fun `a created profile is queued as a document in the account scope`() =
        runTest {
            withFixture { fixture ->
                val queue = FakeSyncRepository()
                val repository = repository(fixture.database(), queue)

                repository.create(profile(WORK, "Work")).getOrThrow()

                val document = queue.enqueuedEntities.single() as ProfileDocument
                assertEquals(ProfileId(WORK), document.id, "the document is the profile's")
                assertEquals("Work", document.name, "the document carries the profile's name")
                assertNull(document.deletedAt, "a profile that lives is not a tombstone")
                assertEquals(
                    SyncScope(ownerId = ACCOUNT, profileId = ""),
                    queue.enqueuedScopes.single(),
                    "a profile belongs to the account, so its document is queued in the " +
                        "account scope and not in the scope of the profile the device works in",
                )
            }
        }

    @Test
    fun `a deleted profile is queued as a tombstone in the account scope`() =
        runTest {
            withFixture { fixture ->
                val queue = FakeSyncRepository()
                val repository = repository(fixture.database(), queue)
                seedProfiles(fixture.database())
                repository.create(profile(WORK, "Work")).getOrThrow()
                queue.enqueuedEntities.clear()
                queue.enqueuedScopes.clear()

                val outcome = repository.deleteWithUnsentChanges(ProfileId(WORK), 0).getOrThrow()

                assertTrue(
                    outcome is ProfileDeleteOutcome.Deleted,
                    "the profile is deleted: $outcome",
                )
                val tombstone = queue.enqueuedEntities.single() as ProfileDocument
                assertEquals(ProfileId(WORK), tombstone.id, "the tombstone is the profile's")
                assertNotNull(tombstone.deletedAt, "the deletion travels as the document's own field")
                assertEquals(
                    SyncScope(ownerId = ACCOUNT, profileId = ""),
                    queue.enqueuedScopes.single(),
                    "the tombstone is queued in the account scope too: every device of the " +
                        "account has to learn that the profile is gone",
                )
            }
        }

    @Test
    fun `the default profile is not queued at all`() =
        runTest {
            withFixture { fixture ->
                val queue = FakeSyncRepository()
                val repository = repository(fixture.database(), queue)

                repository.create(profile(DEFAULT_PROFILE, "Personal", isDefault = true)).getOrThrow()

                assertTrue(
                    queue.enqueuedEntities.isEmpty(),
                    "the default profile is a per-device sentinel: it does not travel",
                )
            }
        }

    @Test
    fun `a remote tombstone without a unit of work fails without touching profile or content`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                seedWorkProfile(database)
                database.taskDao().upsert(taskEntity())
                val queue = FakeSyncRepository()
                val repository = repository(database, queue, unitOfWorkProvider = { null })

                val result = repository.applyRemote(tombstone())

                assertTrue(result.isFailure, "a remote delete without a transaction must not succeed")
                assertTrue(
                    result.exceptionOrNull()?.message?.contains("unit of work") == true,
                    "the failure names the missing transaction: ${result.exceptionOrNull()}",
                )
                assertNotNull(
                    database.profileDao().getById(WORK),
                    "the profile is not partially deleted when its content cannot be wiped",
                )
                assertNotNull(
                    database.taskDao().getByIdForUser("task-1", SCOPED_WORK),
                    "the profile's content is left intact too",
                )
                assertTrue(queue.enqueuedEntities.isEmpty())
            }
        }

    @Test
    fun `a failing content wipe rolls back the remote tombstone and keeps the profile`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                seedWorkProfile(database)
                database.taskDao().upsert(taskEntity())
                val queue = FakeSyncRepository()
                val repository =
                    repository(
                        database,
                        queue,
                        contentResetterProvider = { ThrowingResetter() },
                    )

                val result = repository.applyRemote(tombstone())

                assertTrue(result.isFailure, "the wipe failed, so the delete failed")
                assertNotNull(database.profileDao().getById(WORK))
                assertNotNull(database.taskDao().getByIdForUser("task-1", SCOPED_WORK))
                assertTrue(queue.enqueuedEntities.isEmpty())
            }
        }

    @Test
    fun `a failing profile row delete rolls back the content wipe and skips after-commit work`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                seedWorkProfile(database)
                database.taskDao().upsert(taskEntity())
                val queue = FakeSyncRepository()
                val resetter = RowDeletingResetter(database, SCOPED_WORK)
                val repository =
                    repository(
                        database,
                        queue,
                        contentResetterProvider = { resetter },
                        profileDao = FailingDeleteProfileDao(database.profileDao()),
                    )

                val result = repository.applyRemote(tombstone())

                assertTrue(result.isFailure)
                assertNotNull(database.profileDao().getById(WORK), "the profile row rolled back")
                assertNotNull(
                    database.taskDao().getByIdForUser("task-1", SCOPED_WORK),
                    "the content deleted inside the transaction rolled back too",
                )
                assertFalse(resetter.afterCommitRan, "after-commit work does not run on rollback")
                assertTrue(queue.enqueuedEntities.isEmpty())
            }
        }

    @Test
    fun `a successful remote tombstone wipes content, removes the profile and does not enqueue`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                seedWorkProfile(database)
                database.taskDao().upsert(taskEntity())
                val queue = FakeSyncRepository()
                val resetter = RowDeletingResetter(database, SCOPED_WORK)
                val repository =
                    repository(
                        database,
                        queue,
                        contentResetterProvider = { resetter },
                    )

                repository.applyRemote(tombstone()).getOrThrow()

                assertNull(database.profileDao().getById(WORK))
                assertNull(database.taskDao().getByIdForUser("task-1", SCOPED_WORK))
                assertTrue(resetter.afterCommitRan, "after-commit work runs after the commit")
                assertEquals(1, resetter.wipes)
                assertTrue(queue.enqueuedEntities.isEmpty(), "a remote tombstone is not echoed to the outbox")
            }
        }

    @Test
    fun `applying the same remote tombstone twice is safe`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                seedWorkProfile(database)
                database.taskDao().upsert(taskEntity())
                val queue = FakeSyncRepository()
                val resetter = RowDeletingResetter(database, SCOPED_WORK)
                val repository =
                    repository(
                        database,
                        queue,
                        contentResetterProvider = { resetter },
                    )

                repository.applyRemote(tombstone()).getOrThrow()
                repository.applyRemote(tombstone()).getOrThrow()

                assertNull(database.profileDao().getById(WORK))
                assertNull(database.taskDao().getByIdForUser("task-1", SCOPED_WORK))
                assertTrue(queue.enqueuedEntities.isEmpty())
            }
        }

    @Test
    fun `cancellation before the commit is rethrown and leaves profile and content`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                seedWorkProfile(database)
                database.taskDao().upsert(taskEntity())
                val queue = FakeSyncRepository()
                val repository =
                    repository(
                        database,
                        queue,
                        contentResetterProvider = { CancellingResetter() },
                    )

                assertFailsWith<CancellationException> {
                    repository.applyRemote(tombstone())
                }

                assertNotNull(database.profileDao().getById(WORK))
                assertNotNull(database.taskDao().getByIdForUser("task-1", SCOPED_WORK))
                assertTrue(queue.enqueuedEntities.isEmpty())
            }
        }

    @Test
    fun `cancellation in after-commit work is rethrown after the profile was committed deleted`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                seedProfiles(database)
                seedWorkProfile(database)
                database.taskDao().upsert(taskEntity())
                val queue = FakeSyncRepository()
                val repository =
                    repository(
                        database,
                        queue,
                        contentResetterProvider = {
                            CancellingResetter(
                                database = database,
                                scopedUserId = SCOPED_WORK,
                                cancelAfterCommit = true,
                            )
                        },
                    )

                assertFailsWith<CancellationException> {
                    repository.applyRemote(tombstone())
                }

                assertNull(database.profileDao().getById(WORK))
                assertNull(database.taskDao().getByIdForUser("task-1", SCOPED_WORK))
                assertTrue(queue.enqueuedEntities.isEmpty())
            }
        }

    /** The fixture the tests run against: a real database, in memory. */
    private suspend fun TestScope.withFixture(block: suspend (DatabaseTestFixture) -> Unit) {
        val fixture = DatabaseTestFixture.inMemory()
        try {
            block(fixture)
        } finally {
            fixture.close()
        }
    }

    /** The repository under test, over the fixture's database. */
    private fun TestScope.repository(
        database: AppDatabase,
        queue: FakeSyncRepository,
        unitOfWorkProvider: () -> UnitOfWork? = { RoomUnitOfWork(database) },
        contentResetterProvider: () -> ContentResetter? = { null },
        profileDao: ProfileDao = database.profileDao(),
    ): ProfileRepositoryImpl =
        ProfileRepositoryImpl(
            profileDao = profileDao,
            profileStateStore = null,
            clock = FakeClock(),
            scope = backgroundScope,
            collaborators =
                ProfileRepositoryCollaborators(
                    currentUserProvider = {
                        FakeProfileAwareCurrentUser(initialUserId = UserId.fromString(ACCOUNT))
                    },
                    syncOutboxDaoProvider = { database.syncOutboxDao() },
                    unitOfWorkProvider = unitOfWorkProvider,
                    syncRepositoryProvider = { queue },
                    contentResetterProvider = contentResetterProvider,
                ),
        )

    /** The profile that has to be there for a delete to be allowed. */
    private suspend fun seedProfiles(database: AppDatabase) {
        database.profileDao().upsert(
            ProfileEntity(
                id = DEFAULT_PROFILE,
                name = "Personal",
                emoji = "HOME",
                colorIdx = 0,
                isDefault = true,
                createdAt = 0L,
                updatedAt = 0L,
                userId = ACCOUNT,
            ),
        )
    }

    private suspend fun seedWorkProfile(database: AppDatabase) {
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

    private fun tombstone(id: String = WORK): ProfileDocument =
        ProfileDocument.tombstoneOf(
            profile = profile(id, "Work"),
            owner = UserId.fromString(ACCOUNT),
            deletedAt = kotlin.time.Instant.fromEpochMilliseconds(1_000),
        )

    private fun taskEntity(): TaskEntity =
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
        )

    private class ThrowingResetter : ContentResetter {
        override suspend fun resetContent(afterCommit: ((suspend () -> Unit) -> Unit)?): ContentResetResult =
            error("the wipe failed")
    }

    private class RowDeletingResetter(private val database: AppDatabase, private val scopedUserId: String) :
        ContentResetter {
        var wipes: Int = 0
            private set
        var afterCommitRan: Boolean = false
            private set

        override suspend fun resetContent(afterCommit: ((suspend () -> Unit) -> Unit)?): ContentResetResult {
            wipes++
            database.taskDao().deleteAllForUser(scopedUserId)
            afterCommit?.invoke { afterCommitRan = true }
            return ContentResetResult(listOf("tasks"))
        }
    }

    private class FailingDeleteProfileDao(private val delegate: ProfileDao) : ProfileDao by delegate {
        override suspend fun deleteById(id: String) {
            error("the profile row delete failed")
        }
    }

    private class CancellingResetter(
        private val database: AppDatabase? = null,
        private val scopedUserId: String? = null,
        private val cancelAfterCommit: Boolean = false,
    ) : ContentResetter {
        override suspend fun resetContent(afterCommit: ((suspend () -> Unit) -> Unit)?): ContentResetResult {
            if (cancelAfterCommit) {
                if (database != null && scopedUserId != null) {
                    database.taskDao().deleteAllForUser(scopedUserId)
                }
                afterCommit?.invoke { throw CancellationException("cleanup cancelled") }
                return ContentResetResult(emptyList())
            }
            throw CancellationException("wipe cancelled")
        }
    }

    /** The profile a test creates. */
    private fun profile(
        id: String,
        name: String,
        isDefault: Boolean = false,
    ): Profile =
        Profile(
            id = ProfileId(id),
            name = name,
            emoji = "CASE",
            colorIdx = 1,
            isDefault = isDefault,
            createdAt = kotlin.time.Instant.fromEpochMilliseconds(0),
            updatedAt = kotlin.time.Instant.fromEpochMilliseconds(0),
        )

    private companion object {
        const val ACCOUNT = "account-a"
        const val DEFAULT_PROFILE = "default"
        const val WORK = "work"
        const val SCOPED_WORK = "$WORK/$ACCOUNT"
    }
}
