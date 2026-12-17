package com.singularity.todo.feature.profile

import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.sync.ProfileLifecycleOperation
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The local half of the lifecycle: the change a device makes is journaled,
 * and the journal survives a crash.
 */
@Tag("slow")
@Tag("slow:data")
class ProfileLifecycleJournalTest : ProfileLifecycleFixture() {
    @Test
    fun `a local delete keeps a durable operation that is replayed after restart`() =
        runTest {
            DatabaseTestFixture.onDisk().use { fixture ->
                val clock = MutableClock()
                val first = fixture.database()
                seedProfile(first, p, ownerA)
                seedProfile(first, q, ownerA, isDefault = true)
                val firstJournal = journal(first, clock)
                val repo = profileRepository(first, ownerA, firstJournal, backgroundScope)

                repo.delete(p).getOrThrow()
                val queued = first.profileLifecycleOutboxDao().getPending(Long.MAX_VALUE, ownerA.value).single()
                assertEquals(ProfileLifecycleOperation.DELETE.wireName, queued.operation)
                assertEquals(p.value, queued.profileId)
                first.close()

                val reopened = fixture.reopen()
                val api = FakeLifecycleApi(clock)
                val service = service(reopened, ownerA, api, ActiveSelection(q), ResetRecorder(), clock)
                service.syncOnce().getOrThrow()

                assertEquals(listOf(queued.operationId), api.deleteOperationIds)
                assertEquals(0, reopened.profileLifecycleOutboxDao().countForOwner(ownerA.value))
            }
        }

    @Test
    fun `a failed journal write rolls back the profile deletion`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                seedProfile(db, p, ownerA)
                seedProfile(db, q, ownerA, isDefault = true)
                val failingJournal =
                    object : ProfileLifecycleJournal {
                        override suspend fun recordUpsert(
                            ownerId: String,
                            profile: Profile,
                        ) = Unit

                        override suspend fun recordDelete(
                            ownerId: String,
                            profileId: ProfileId,
                        ) {
                            error("journal write failed")
                        }

                        override suspend fun isTombstoned(
                            ownerId: String,
                            profileId: ProfileId,
                        ): Boolean = false
                    }
                val repo = profileRepository(db, ownerA, failingJournal, backgroundScope)

                assertTrue(repo.delete(p).isFailure)
                assertNotNull(db.profileDao().getById(p.value), "the profile must survive the rolled-back delete")
            }
        }

    @Test
    fun `a tombstoned profile id cannot be created locally again`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                seedProfile(db, p, ownerA)
                seedProfile(db, q, ownerA, isDefault = true)
                val clock = MutableClock()
                service(
                    db,
                    ownerA,
                    FakeLifecycleApi(clock, listOf(tombstone(p, 50))),
                    ActiveSelection(q),
                    ResetRecorder(),
                    clock,
                ).syncOnce().getOrThrow()

                val repo = profileRepository(db, ownerA, journal(db, clock), backgroundScope)
                val result =
                    repo.create(
                        Profile(
                            id = p,
                            name = "Same name, old id",
                            emoji = "🏠",
                            colorIdx = 0,
                            isDefault = false,
                            createdAt = clock.now(),
                            updatedAt = clock.now(),
                        ),
                    )
                assertTrue(result.isFailure)
            }
        }

    @Test
    fun `a profile cannot be renamed to a name the server would refuse`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                seedProfile(db, p, ownerA)
                seedProfile(db, q, ownerA, isDefault = true)
                val clock = MutableClock()
                val repo = profileRepository(db, ownerA, journal(db, clock), backgroundScope)

                val result = repo.update(named(p, "  ", clock))

                assertTrue(result.isFailure)
                assertEquals(0, db.profileLifecycleOutboxDao().countForOwner(ownerA.value))
            }
        }
}
