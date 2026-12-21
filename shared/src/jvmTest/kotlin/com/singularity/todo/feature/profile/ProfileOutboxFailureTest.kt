package com.singularity.todo.feature.profile

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.core.sync.SyncOutboxEntity
import com.singularity.todo.core.sync.SyncRepository
import com.singularity.todo.core.sync.SyncScope
import com.singularity.todo.core.sync.SyncableEntity
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * A profile mutation is only successful when its outbox document was queued.
 *
 * A profile row and the document that announces it are one transaction; an enqueue
 * error must fail the operation and roll the row back, not be logged and forgotten.
 */
@Tag("fast")
class ProfileOutboxFailureTest {
    @Test
    fun `create fails and writes nothing when enqueue fails`() =
        runTest {
            withFixture { fixture ->
                val queue = FakeSyncRepository().apply { enqueueFailure = AppError.Persistence("disk full") }
                val repository = repository(fixture.database(), queue)

                val result = repository.create(profile(WORK, "Work"))

                assertTrue(result.isFailure, "create must report the enqueue failure")
                assertNull(
                    fixture.database().profileDao().getById(WORK),
                    "the row must be rolled back when its outbox document could not be queued",
                )
                assertTrue(queue.enqueuedEntities.isEmpty())
            }
        }

    @Test
    fun `update fails and keeps the previous row when enqueue fails`() =
        runTest {
            withFixture { fixture ->
                seedProfiles(fixture.database())
                val queue = FakeSyncRepository().apply { enqueueFailure = AppError.Persistence("disk full") }
                val repository = repository(fixture.database(), queue)

                val result = repository.update(profile(WORK, "Renamed"))

                assertTrue(result.isFailure, "update must report the enqueue failure")
                assertEquals(
                    "Work",
                    assertNotNull(fixture.database().profileDao().getById(WORK)).name,
                    "the stored profile keeps its old name after the rollback",
                )
            }
        }

    @Test
    fun `delete fails and keeps the profile when enqueue fails`() =
        runTest {
            withFixture { fixture ->
                seedProfiles(fixture.database())
                val queue = FakeSyncRepository().apply { enqueueFailure = AppError.Persistence("disk full") }
                val repository = repository(fixture.database(), queue)

                val result = repository.deleteWithUnsentChanges(ProfileId(WORK), 0)

                assertTrue(result.isFailure, "delete must report the enqueue failure")
                assertNotNull(
                    fixture.database().profileDao().getById(WORK),
                    "the profile must remain when its tombstone could not be queued",
                )
                assertNotNull(fixture.database().profileDao().getById(DEFAULT_PROFILE))
            }
        }

    @Test
    fun `a real outbox row enqueued before a failure is rolled back with the profile change`() =
        runTest {
            withFixture { fixture ->
                val database = fixture.database()
                val queue = OutboxThenFailSyncRepository(database, AppError.Persistence("disk full"))

                val created = repository(database, queue).create(profile(WORK, "Work"))
                assertTrue(created.isFailure)
                assertNull(database.profileDao().getById(WORK))
                assertEquals(0, database.syncOutboxDao().countForOwner(ACCOUNT))

                seedProfiles(database)
                val updated = repository(database, queue).update(profile(WORK, "Renamed"))
                assertTrue(updated.isFailure)
                assertEquals("Work", assertNotNull(database.profileDao().getById(WORK)).name)
                assertEquals(0, database.syncOutboxDao().countForOwner(ACCOUNT))

                val deleted = repository(database, queue).deleteWithUnsentChanges(ProfileId(WORK), 0)
                assertTrue(deleted.isFailure)
                assertNotNull(database.profileDao().getById(WORK))
                assertEquals(0, database.syncOutboxDao().countForOwner(ACCOUNT))
            }
        }

    /**
     * Writes a real outbox row inside the caller's transaction and then fails, so
     * rollback must remove both the profile mutation and the half-queued patch.
     */
    private class OutboxThenFailSyncRepository(private val database: AppDatabase, private val failure: Throwable) :
        FakeSyncRepository() {
        override suspend fun enqueue(
            entity: SyncableEntity,
            scope: SyncScope,
        ): Result<Unit> {
            database.syncOutboxDao().insert(
                SyncOutboxEntity(
                    patchId = "patch-${entity.syncId}",
                    ownerId = scope.ownerId,
                    profileId = scope.profileId,
                    entityId = entity.syncId,
                    entityType = entity.docType.key,
                    payload = "{}",
                    createdAt = 0L,
                ),
            )
            throw failure
        }
    }

    private suspend fun TestScope.withFixture(block: suspend (DatabaseTestFixture) -> Unit) {
        val fixture = DatabaseTestFixture.inMemory()
        try {
            block(fixture)
        } finally {
            fixture.close()
        }
    }

    private fun TestScope.repository(
        database: AppDatabase,
        queue: SyncRepository,
    ): ProfileRepositoryImpl =
        ProfileRepositoryImpl(
            profileDao = database.profileDao(),
            profileStateStore = null,
            clock = FakeClock(),
            scope = backgroundScope,
            collaborators =
                ProfileRepositoryCollaborators(
                    currentUserProvider = {
                        FakeProfileAwareCurrentUser(initialUserId = UserId.fromString(ACCOUNT))
                    },
                    syncOutboxDaoProvider = { database.syncOutboxDao() },
                    unitOfWorkProvider = { RoomUnitOfWork(database) },
                    syncRepositoryProvider = { queue },
                ),
        )

    private suspend fun seedProfiles(database: AppDatabase) {
        database.profileDao().upsert(
            ProfileEntity(
                id = DEFAULT_PROFILE,
                name = "Personal",
                emoji = "🏠",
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
                emoji = "💼",
                colorIdx = 2,
                isDefault = false,
                createdAt = 0L,
                updatedAt = 0L,
                userId = ACCOUNT,
            ),
        )
    }

    private fun profile(
        id: String,
        name: String,
    ): Profile =
        Profile(
            id = ProfileId(id),
            name = name,
            emoji = "💼",
            colorIdx = 2,
            isDefault = false,
            createdAt = Instant.fromEpochMilliseconds(0),
            updatedAt = Instant.fromEpochMilliseconds(0),
        )

    private companion object {
        const val ACCOUNT = "account-a"
        const val DEFAULT_PROFILE = "default"
        const val WORK = "work"
    }
}
