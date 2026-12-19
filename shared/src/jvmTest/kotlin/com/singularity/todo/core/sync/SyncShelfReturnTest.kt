package com.singularity.todo.core.sync

import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Tag("slow")
@Tag("slow:data")
class SyncShelfReturnTest {
    @Test
    fun `a reachable cycle delivers a shelved patch without returning inbound events`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val patch = SyncReliabilitySeed.patch(scope)
                val outbound = shelved(patch)
                val inbound = outbound.copy(patchId = "pull:unreadable", payload = "unreadable")
                val other = shelved(SyncReliabilitySeed.patch(SyncReliabilitySeed.otherScope, "other"))
                val shelf = fixture.db.syncDeadLetterDao()
                shelf.insert(outbound)
                shelf.insert(inbound)
                shelf.insert(other)
                val api = FakeSyncApiClient(BatchPushResponse(listOf(PatchResult(patch.patchId, ok = true))))

                val engine = fixture.engine(this, api, MutableClock(), active = scope)
                val outcome = assertIs<SyncOutcome.Completed>(engine.syncOnce())
                assertEquals(1, outcome.push.getOrThrow().succeeded)
                assertEquals(
                    patch.patchId,
                    api.pushCalls
                        .single()
                        .patches
                        .single()
                        .patchId,
                )
                assertEquals(0, fixture.db.syncOutboxDao().countForOwner(scope.ownerId))
                assertEquals(setOf(inbound, other), shelf.getAll().toSet())
                engine.syncOnce()
                assertEquals(1, api.pushCalls.size)
            }
        }

    @Test
    fun `a cycle that cannot reach the server leaves the shelf in place`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val outbound = shelved(SyncReliabilitySeed.patch(scope))
                fixture.db.syncDeadLetterDao().insert(outbound)
                val api =
                    object : FakeSyncApiClient() {
                        override suspend fun testConnection(): Result<Unit> =
                            Result.failure(IllegalStateException("offline"))
                    }
                api.failWith = IllegalStateException("offline")
                fixture.engine(this, api, MutableClock(), active = scope).syncOnce()
                assertTrue(api.pushCalls.isEmpty())
                assertEquals(listOf(outbound), fixture.db.syncDeadLetterDao().getAll())
                assertEquals(0, fixture.db.syncOutboxDao().countForOwner(scope.ownerId))
            }
        }

    @Test
    fun `an already queued patch is delivered once when its shelf copy returns`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val patch = SyncReliabilitySeed.patch(scope)
                fixture.db.syncOutboxDao().insert(patch)
                fixture.db.syncDeadLetterDao().insert(shelved(patch))
                val api = FakeSyncApiClient(BatchPushResponse(listOf(PatchResult(patch.patchId, ok = true))))
                fixture.engine(this, api, MutableClock(), active = scope).syncOnce()
                assertEquals(
                    1,
                    api.pushCalls
                        .single()
                        .patches.size,
                )
                assertTrue(
                    fixture.db
                        .syncDeadLetterDao()
                        .getAll()
                        .isEmpty(),
                )
                assertEquals(0, fixture.db.syncOutboxDao().countForOwner(scope.ownerId))
            }
        }

    @Test
    fun `a returned patch uses a fresh ordinary retry budget and can be shelved again`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val patch = SyncReliabilitySeed.patch(scope)
                fixture.db.syncDeadLetterDao().insert(shelved(patch))
                val api =
                    FakeSyncApiClient(BatchPushResponse(listOf(PatchResult(patch.patchId, ok = false, error = "busy"))))
                val clock = MutableClock()
                val policy = SyncWorkBudget.patchRetryPolicy
                val engine = fixture.engine(this, api, clock, active = scope)
                repeat(policy.maxAttempts) { attempt ->
                    engine.syncOnce()
                    clock.advanceBy(policy.delayFor(attempt + 1))
                }
                val row =
                    fixture.db
                        .syncDeadLetterDao()
                        .getAll()
                        .single()
                assertEquals(policy.maxAttempts, row.attempts)
                assertEquals(patch.payload, row.payload)
                assertEquals(scope.ownerId, row.ownerId)
                assertEquals(scope.profileId, row.profileId)
                assertEquals(0, fixture.db.syncOutboxDao().countForOwner(scope.ownerId))
                assertEquals(policy.maxAttempts, api.pushCalls.size)
                api.pushResponses += BatchPushResponse(listOf(PatchResult(patch.patchId, ok = true)))
                val accepted = assertIs<SyncOutcome.Completed>(engine.syncOnce())
                assertEquals(1, accepted.push.getOrThrow().succeeded)
                assertTrue(
                    fixture.db
                        .syncDeadLetterDao()
                        .getAll()
                        .isEmpty(),
                )
            }
        }

    @Test
    fun `two Room instances returning a patch preserve an existing claim and backoff`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val patch =
                    SyncReliabilitySeed
                        .patch(
                            scope,
                        ).copy(attempts = 2, nextAttemptAt = 100, claimToken = "claimed")
                fixture.db.syncOutboxDao().insert(patch)
                fixture.db.syncDeadLetterDao().insert(shelved(patch))
                val second = fixture.anotherInstance()
                val start = CompletableDeferred<Unit>()
                val jobs =
                    listOf(fixture.db, second).map { db ->
                        async {
                            start.await()
                            db.syncDeadLetterDao().restoreOutboundForOwner(scope.ownerId, db.syncOutboxDao())
                        }
                    }
                start.complete(Unit)
                jobs.awaitAll()
                assertEquals(patch, second.syncOutboxDao().getByPatchId(patch.patchId))
                assertEquals(1, second.syncOutboxDao().countForOwner(scope.ownerId))
                assertTrue(second.syncDeadLetterDao().getAll().isEmpty())
            }
        }

    @Test
    fun `a shelf deletion failure rolls back the queue insertion`() =
        runTest {
            DatabaseTestFixture.onDisk().use { fixture ->
                val db = fixture.database()
                SyncReliabilitySeed.plant(db)
                val scope = SyncReliabilitySeed.liveScope
                val patch = SyncReliabilitySeed.patch(scope)
                val row = shelved(patch)
                db.syncDeadLetterDao().insert(row)
                fixture.connect().use { connection ->
                    connection
                        .prepare(
                            "CREATE TRIGGER fail_return BEFORE DELETE ON sync_dead_letter " +
                                "BEGIN SELECT RAISE(ABORT, 'return failed'); END",
                        ).use { it.step() }
                }
                assertFailsWith<Exception> {
                    db.syncDeadLetterDao().restoreOutboundForOwner(scope.ownerId, db.syncOutboxDao())
                }
                assertEquals(0, db.syncOutboxDao().countForOwner(scope.ownerId))
                assertEquals(listOf(row), db.syncDeadLetterDao().getAll())
                fixture.connect().use { connection -> connection.prepare("DROP TRIGGER fail_return").use { it.step() } }
                db.syncDeadLetterDao().restoreOutboundForOwner(scope.ownerId, db.syncOutboxDao())
                assertNotNull(db.syncOutboxDao().getByPatchId(patch.patchId))
                assertTrue(db.syncDeadLetterDao().getAll().isEmpty())
            }
        }

    @Test
    fun `cancellation after the queue insertion rolls back the return`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val patch = SyncReliabilitySeed.patch(scope)
                val row = shelved(patch)
                val outbox = fixture.db.syncOutboxDao()
                val shelf = fixture.db.syncDeadLetterDao()
                shelf.insert(row)
                val cancelled =
                    object : SyncOutboxDao by outbox {
                        override suspend fun insertIfAbsent(entity: SyncOutboxEntity): Long {
                            outbox.insertIfAbsent(entity)
                            throw CancellationException("cancel return")
                        }
                    }
                assertFailsWith<CancellationException> { shelf.restoreOutboundForOwner(scope.ownerId, cancelled) }
                assertEquals(0, outbox.countForOwner(scope.ownerId))
                assertEquals(listOf(row), shelf.getAll())
            }
        }

    private fun shelved(patch: SyncOutboxEntity) =
        SyncDeadLetterEntity(
            patchId = patch.patchId,
            ownerId = patch.ownerId,
            profileId = patch.profileId,
            entityId = patch.entityId,
            entityType = patch.entityType,
            payload = patch.payload,
            createdAt = patch.createdAt,
            failedAt = 10,
            attempts = 10,
            lastError = "busy",
        )
}
