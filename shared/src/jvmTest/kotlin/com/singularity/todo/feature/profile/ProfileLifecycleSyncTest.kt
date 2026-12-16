package com.singularity.todo.feature.profile

import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.sync.ProfileLifecycleChange
import com.singularity.todo.core.sync.SyncProtocol
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The feed half of the lifecycle: what the server says is applied, and what
 * it refuses is not retried forever.
 */
@Tag("slow")
@Tag("slow:data")
class ProfileLifecycleSyncTest : ProfileLifecycleFixture() {
    @Test
    fun `a tombstone applies while another profile is active and removes only the target`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                seedProfile(db, p, ownerA)
                seedProfile(db, q, ownerA, isDefault = true)
                val pUser = scopedUserIdFor(p, ownerA)
                val qUser = scopedUserIdFor(q, ownerA)
                db.taskDao().upsert(task("task-p", pUser))
                db.taskDao().upsert(task("task-q", qUser))
                val resetter = ResetRecorder { user -> db.taskDao().deleteAllForUser(user.value) }
                val selection = ActiveSelection(q)
                val clock = MutableClock()
                val service =
                    service(db, ownerA, FakeLifecycleApi(clock, listOf(tombstone(p, 10))), selection, resetter, clock)

                service.syncOnce().getOrThrow()

                assertEquals(listOf(pUser), resetter.users)
                assertEquals(q, selection.activeProfileId.value)
                assertTrue(db.taskDao().listAllForUser(pUser.value).isEmpty())
                assertEquals(listOf("task-q"), db.taskDao().listAllForUser(qUser.value).map { it.id })
                assertNull(db.profileDao().getById(p.value))
                assertNotNull(db.profileDao().getById(q.value))
            }
        }

    @Test
    fun `a profile switch during a suspended cleanup does not redirect the deletion`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                seedProfile(db, p, ownerA)
                seedProfile(db, q, ownerA, isDefault = true)
                val pUser = scopedUserIdFor(p, ownerA)
                val qUser = scopedUserIdFor(q, ownerA)
                db.taskDao().upsert(task("task-p", pUser))
                db.taskDao().upsert(task("task-q", qUser))
                val reached = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                val resetter =
                    ResetRecorder { user ->
                        reached.complete(Unit)
                        resume.await()
                        db.taskDao().deleteAllForUser(user.value)
                    }
                val selection = ActiveSelection(q)
                val clock = MutableClock()
                val service =
                    service(db, ownerA, FakeLifecycleApi(clock, listOf(tombstone(p, 10))), selection, resetter, clock)

                val sync = async { service.syncOnce() }
                reached.await()
                // The user moves to the profile being deleted while its cleanup is suspended.
                selection.select(p)
                resume.complete(Unit)
                sync.await().getOrThrow()

                assertEquals(listOf(pUser), resetter.users)
                assertTrue(db.taskDao().listAllForUser(pUser.value).isEmpty())
                assertEquals(listOf("task-q"), db.taskDao().listAllForUser(qUser.value).map { it.id })
                assertNull(db.profileDao().getById(p.value))
                assertNotNull(db.profileDao().getById(q.value))
                assertEquals(q, selection.activeProfileId.value)
            }
        }

    @Test
    fun `deleting the active profile selects a valid fallback`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                seedProfile(db, p, ownerA)
                seedProfile(db, q, ownerA, isDefault = true)
                val selection = ActiveSelection(p)
                val clock = MutableClock()
                val service =
                    service(
                        db,
                        ownerA,
                        FakeLifecycleApi(clock, listOf(tombstone(p, 11))),
                        selection,
                        ResetRecorder(),
                        clock,
                    )

                service.syncOnce().getOrThrow()

                assertEquals(q, selection.activeProfileId.value)
                assertEquals(listOf(p to q), selection.activations)
            }
        }

    @Test
    fun `deleting the last profile creates a fresh fallback id`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                seedProfile(db, p, ownerA, isDefault = true)
                val selection = ActiveSelection(p)
                val clock = MutableClock()
                val api = FakeLifecycleApi(clock, listOf(tombstone(p, 12)))
                val service = service(db, ownerA, api, selection, ResetRecorder(), clock)

                service.syncOnce().getOrThrow()

                val remaining = db.profileDao().listOwnedBy(ownerA.value).single()
                assertNotEquals(p.value, remaining.id)
                assertEquals(remaining.id, selection.activeProfileId.value.value)
                assertTrue(remaining.isDefault)
            }
        }

    @Test
    fun `the cursor stays behind a failed tombstone and advances after the retry`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                seedProfile(db, p, ownerA)
                seedProfile(db, q, ownerA, isDefault = true)
                val clock = MutableClock()
                val resetter = ResetRecorder().apply { fail = true }
                val api = FakeLifecycleApi(clock, listOf(tombstone(p, 20)))
                val service = service(db, ownerA, api, ActiveSelection(q), resetter, clock)

                assertTrue(service.syncOnce().isFailure)
                assertEquals(0L, db.profileLifecycleStateDao().get(ownerA.value)?.lastLsn)

                resetter.fail = false
                service.syncOnce().getOrThrow()
                assertEquals(20L, db.profileLifecycleStateDao().get(ownerA.value)?.lastLsn)
                assertNotNull(db.profileTombstoneDao().get(ownerA.value, p.value))
            }
        }

    @Test
    fun `pending document work is preserved when its profile is tombstoned`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                seedProfile(db, p, ownerA)
                seedProfile(db, q, ownerA, isDefault = true)
                db.syncOutboxDao().insert(documentPatch(ownerA, p))
                val clock = MutableClock()
                val service =
                    service(
                        db,
                        ownerA,
                        FakeLifecycleApi(clock, listOf(tombstone(p, 30))),
                        ActiveSelection(q),
                        ResetRecorder(),
                        clock,
                    )

                service.syncOnce().getOrThrow()

                val shelf = db.syncDeadLetterDao().getAll().single()
                assertEquals(SyncProtocol.PROFILE_DELETED, shelf.lastError)
                assertEquals("{}", shelf.payload)
                assertTrue(
                    db.syncOutboxDao().watchPending().first().none {
                        it.ownerId == ownerA.value && it.profileId == p.value
                    },
                )
            }
        }

    @Test
    fun `a queued operation is not sent under another account`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                seedProfile(db, p, ownerA)
                seedProfile(db, q, ownerA, isDefault = true)
                val clock = MutableClock()
                db.profileLifecycleOutboxDao().insert(
                    deleteIntent(ownerA, p, "op-account-a", clock.millis),
                )
                val api = FakeLifecycleApi(clock)

                service(db, ownerB, api, ActiveSelection(q), ResetRecorder(), clock).syncOnce().getOrThrow()
                assertTrue(api.deleteOperationIds.isEmpty())
                assertEquals(1, db.profileLifecycleOutboxDao().countForOwner(ownerA.value))

                service(db, ownerA, api, ActiveSelection(q), ResetRecorder(), clock).syncOnce().getOrThrow()
                assertEquals(listOf("op-account-a"), api.deleteOperationIds)
            }
        }

    @Test
    fun `an account switch during a lifecycle RPC does not apply the stale response`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                seedProfile(db, p, ownerA)
                seedProfile(db, q, ownerA, isDefault = true)
                val clock = MutableClock()
                db.profileLifecycleOutboxDao().insert(
                    upsertIntent(ownerA, p, "op-switch", 1L, clock.millis),
                )
                val authRepository = FakeAuthRepository(signedIn(ownerA))
                val api = FakeLifecycleApi(clock).apply { upsertGate = CompletableDeferred() }
                val service =
                    service(
                        db,
                        ownerA,
                        api,
                        ActiveSelection(q),
                        ResetRecorder(),
                        clock,
                        authRepository,
                    )

                val sync = async { service.syncOnce() }
                api.upsertStarted.await()
                (authRepository.currentSession as MutableStateFlow<Session>).value = signedIn(ownerB)
                api.upsertGate?.complete(Unit)

                val result = sync.await()
                assertTrue(result.isFailure)
                assertEquals(listOf("op-switch"), api.upsertOperationIds)
                assertEquals(1, db.profileLifecycleOutboxDao().countForOwner(ownerA.value))

                (authRepository.currentSession as MutableStateFlow<Session>).value = signedIn(ownerA)
                clock.advanceBy(31_000)
                service.syncOnce().getOrThrow()
                assertEquals(listOf("op-switch", "op-switch"), api.upsertOperationIds)
                assertEquals(0, db.profileLifecycleOutboxDao().countForOwner(ownerA.value))
            }
        }

    @Test
    fun `an account switch during a delete RPC does not acknowledge the stale operation`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                seedProfile(db, p, ownerA)
                seedProfile(db, q, ownerA, isDefault = true)
                val clock = MutableClock()
                db.profileLifecycleOutboxDao().insert(
                    deleteIntent(ownerA, p, "op-switch-delete", clock.millis),
                )
                val authRepository = FakeAuthRepository(signedIn(ownerA))
                val api = FakeLifecycleApi(clock).apply { deleteGate = CompletableDeferred() }
                val service =
                    service(
                        db,
                        ownerA,
                        api,
                        ActiveSelection(q),
                        ResetRecorder(),
                        clock,
                        authRepository,
                    )

                val sync = async { service.syncOnce() }
                api.deleteStarted.await()
                (authRepository.currentSession as MutableStateFlow<Session>).value = signedIn(ownerB)
                api.deleteGate?.complete(Unit)

                val result = sync.await()
                assertTrue(result.isFailure)
                assertEquals(listOf("op-switch-delete"), api.deleteOperationIds)
                assertEquals(1, db.profileLifecycleOutboxDao().countForOwner(ownerA.value))

                (authRepository.currentSession as MutableStateFlow<Session>).value = signedIn(ownerA)
                clock.advanceBy(31_000)
                service.syncOnce().getOrThrow()
                assertEquals(listOf("op-switch-delete", "op-switch-delete"), api.deleteOperationIds)
                assertEquals(0, db.profileLifecycleOutboxDao().countForOwner(ownerA.value))
            }
        }

    @Test
    fun `a retry after a lost response reuses the operation id`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                seedProfile(db, p, ownerA)
                seedProfile(db, q, ownerA, isDefault = true)
                val clock = MutableClock()
                db.profileLifecycleOutboxDao().insert(deleteIntent(ownerA, p, "op-retry", clock.millis))
                val api = FakeLifecycleApi(clock).apply { deleteFailures = 1 }
                val service = service(db, ownerA, api, ActiveSelection(q), ResetRecorder(), clock)

                // The delivery failed, but the account's documents must not wait for it:
                // the operation stays queued and the cycle carries on.
                service.syncOnce().getOrThrow()
                assertEquals(1, db.profileLifecycleOutboxDao().countForOwner(ownerA.value))

                clock.advanceBy(31_000)
                service.syncOnce().getOrThrow()

                assertEquals(listOf("op-retry", "op-retry"), api.deleteOperationIds)
                assertEquals(0, db.profileLifecycleOutboxDao().countForOwner(ownerA.value))
            }
        }

    @Test
    fun `duplicate lifecycle delivery is idempotent`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                seedProfile(db, p, ownerA)
                seedProfile(db, q, ownerA, isDefault = true)
                val clock = MutableClock()
                val api = FakeLifecycleApi(clock, listOf(tombstone(p, 40))).apply { alwaysReplay = true }
                val service = service(db, ownerA, api, ActiveSelection(q), ResetRecorder(), clock)

                service.syncOnce().getOrThrow()
                service.syncOnce().getOrThrow()

                assertEquals(40L, db.profileLifecycleStateDao().get(ownerA.value)?.lastLsn)
                assertEquals(1, db.profileTombstoneDao().countForOwner(ownerA.value))
            }
        }

    @Test
    fun `the server's answer to a rename that lost is applied locally`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                seedProfile(db, p, ownerA)
                seedProfile(db, q, ownerA, isDefault = true)
                val clock = MutableClock()
                val repo = profileRepository(db, ownerA, journal(db, clock), backgroundScope)
                repo.update(named(p, "Work", clock)).getOrThrow()
                val api =
                    FakeLifecycleApi(clock).apply {
                        // The server keeps the newer row and says so in the answer.
                        staleAnswer =
                            ProfileLifecycleChange(
                                profileId = p.value,
                                name = "Home",
                                emoji = "🏠",
                                colorIdx = 0,
                                isDefault = false,
                                createdAt = 1L,
                                updatedAt = 2L,
                                lifecycleLsn = 7L,
                                stale = true,
                            )
                    }

                service(db, ownerA, api, ActiveSelection(q), ResetRecorder(), clock).syncOnce().getOrThrow()

                // The rename this device made lost, and the row the server kept is the
                // one this device shows now.
                assertEquals("Home", db.profileDao().getById(p.value)?.name)
            }
        }

    @Test
    fun `a profile row another account left behind does not stop the feed`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                // The literal default profile of the account this device has replaced.
                seedProfile(db, ProfileId.default, ownerA, isDefault = true)
                val clock = MutableClock()
                val api =
                    FakeLifecycleApi(
                        clock,
                        listOf(
                            ProfileLifecycleChange(
                                profileId = ProfileId.default.value,
                                name = "Personal",
                                emoji = "🏠",
                                colorIdx = 0,
                                isDefault = true,
                                createdAt = 1L,
                                updatedAt = 2L,
                                lifecycleLsn = 3L,
                            ),
                        ),
                    )

                service(db, ownerB, api, ActiveSelection(ProfileId.default), ResetRecorder(), clock)
                    .syncOnce()
                    .getOrThrow()

                // The row belongs to the account that is signed in now: the feed is
                // account-scoped, and one row must not be able to end the account's sync.
                assertEquals(ownerB.value, db.profileDao().getById(ProfileId.default.value)?.userId)
            }
        }

    @Test
    fun `the patches the reset queues itself are dropped with the rest of the scope`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                seedProfile(db, p, ownerA)
                seedProfile(db, q, ownerA, isDefault = true)
                db.syncOutboxDao().insert(documentPatch(ownerA, p))
                val clock = MutableClock()
                val resetter =
                    ResetRecorder {
                        // What the reset itself queues: a delete patch of its own, with a
                        // patch id the cleanup never saw.
                        db.syncOutboxDao().insert(documentPatch(ownerA, p).copy(patchId = "patch-from-reset"))
                    }

                service(
                    db,
                    ownerA,
                    FakeLifecycleApi(clock, listOf(tombstone(p, 60))),
                    ActiveSelection(q),
                    resetter,
                    clock,
                ).syncOnce()
                    .getOrThrow()

                assertTrue(
                    db
                        .syncOutboxDao()
                        .watchPending()
                        .first()
                        .isEmpty(),
                )
                assertEquals(1, db.syncDeadLetterDao().countForOwner(ownerA.value))
            }
        }

    @Test
    fun `one operation that cannot be delivered does not strand the ones behind it`() =
        runTest {
            DatabaseTestFixture.inMemory().use { fixture ->
                val db = fixture.database()
                seedProfile(db, p, ownerA)
                seedProfile(db, q, ownerA, isDefault = true)
                val clock = MutableClock()
                db.profileLifecycleOutboxDao().insert(upsertIntent(ownerA, p, "op-first", 1L, clock.millis))
                db.profileLifecycleOutboxDao().insert(upsertIntent(ownerA, q, "op-second", 2L, clock.millis))
                val api = FakeLifecycleApi(clock).apply { upsertFailures = 1 }

                service(db, ownerA, api, ActiveSelection(q), ResetRecorder(), clock).syncOnce().getOrThrow()

                // Both operations were attempted; the one that failed stays queued and
                // the one behind it was delivered.
                assertEquals(listOf("op-first", "op-second"), api.upsertOperationIds)
                assertEquals(1, db.profileLifecycleOutboxDao().countForOwner(ownerA.value))
            }
        }
}
