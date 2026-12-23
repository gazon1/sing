package com.singularity.todo.core.sync

import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Tag("slow")
@Tag("slow:data")
class SyncOutboxExhaustionTest {
    @Test
    fun `the real retry budget shelves the original patch under its own scope`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val active = SyncReliabilitySeed.liveScope
                val pending = SyncReliabilitySeed.patch(active)
                val other = SyncReliabilitySeed.patch(SyncReliabilitySeed.otherScope, patchId = "other-patch")
                val clock = MutableClock()
                val db = fixture.db
                db.syncOutboxDao().insert(pending)
                db.syncOutboxDao().insert(other)
                val api =
                    FakeSyncApiClient(
                        pushResponse =
                            BatchPushResponse(
                                listOf(PatchResult(pending.patchId, ok = false, error = "server busy")),
                            ),
                    )
                fixture.engine(this, api, clock, active).use { engine ->
                    repeat(SyncWorkBudget.patchMaxAttempts) { index ->
                        assertEquals(1, engine.push().getOrThrow().failed)
                        if (index + 1 < SyncWorkBudget.patchMaxAttempts) {
                            val deferred =
                                db
                                    .syncOutboxDao()
                                    .getPending(
                                        Long.MAX_VALUE,
                                        active.ownerId,
                                        active.profileId,
                                    ).single()
                            assertEquals(index + 1, deferred.attempts)
                            val next = assertNotNull(deferred.nextAttemptAt)
                            assertTrue(
                                db.syncOutboxDao().getPending(clock.millis, active.ownerId, active.profileId).isEmpty(),
                            )
                            assertTrue(db.syncDeadLetterDao().getAll().isEmpty())
                            clock.advanceBy(next - clock.millis)
                        }
                    }
                }
                assertEquals(SyncWorkBudget.patchMaxAttempts, api.pushCalls.size)
                assertTrue(api.pushCalls.all { it.patches.map(DeltaPatch::patchId) == listOf(pending.patchId) })
                val shelved = db.syncDeadLetterDao().getAll().single()
                assertEquals(pending.patchId, shelved.patchId)
                assertEquals(active.ownerId, shelved.ownerId)
                assertEquals(active.profileId, shelved.profileId)
                assertEquals(pending.payload, shelved.payload)
                assertEquals(SyncWorkBudget.patchMaxAttempts, shelved.attempts)
                assertEquals("server busy", shelved.lastError)
                assertEquals(0, db.syncOutboxDao().countForScope(active.ownerId, active.profileId))
                assertEquals(1, db.syncOutboxDao().countForScope(other.ownerId, other.profileId))
            }
        }
}
