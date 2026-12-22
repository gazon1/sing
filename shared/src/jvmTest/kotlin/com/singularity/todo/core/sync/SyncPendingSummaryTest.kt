package com.singularity.todo.core.sync

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The owner's pending summary — the projection the engine's status is built from.
 *
 * A change that is waiting and a change the server refused for good are two
 * different things, and only the second one is a refusal. The shelf's `reject:`
 * prefix is the only record of a refusal: a queued row that carries an error is a
 * change that could not be sent yet, and a shelf row whose retry budget ran out
 * is a change the next reachable cycle puts back on the queue.
 */
@Tag("slow")
@Tag("slow:data")
class SyncPendingSummaryTest {
    @Test
    fun `a queued change with an error is work, not a refusal`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val queued = SyncReliabilitySeed.patch(scope, "waiting")
                fixture.db.syncOutboxDao().insert(queued)
                fixture.db.syncOutboxDao().markFailed(
                    id = queued.patchId,
                    error = "server busy",
                    nextAttemptAt = 10_000L,
                )

                val summary = summary(fixture, scope.ownerId)
                assertEquals(1, summary.count, "the change is still owed to the server")
                assertFalse(
                    summary.hasRejected,
                    "the last error is a record of an attempt, not a classification of the change",
                )
            }
        }

    @Test
    fun `a shelved change whose retry budget ran out is work, not a refusal`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                fixture.db.syncDeadLetterDao().insert(shelved(SyncReliabilitySeed.patch(scope, "returnable")))

                val summary = summary(fixture, scope.ownerId)
                assertEquals(1, summary.count, "the change is still owed to the server")
                assertFalse(
                    summary.hasRejected,
                    "the next reachable cycle returns it to the queue, so it was not refused",
                )
            }
        }

    @Test
    fun `a terminally refused change is a refusal`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val refused = SyncReliabilitySeed.patch(scope, "refused")
                fixture.db.syncDeadLetterDao().insert(
                    shelved(refused).copy(patchId = SyncDeadLetterEntity.rejectedKey(refused.patchId)),
                )

                val summary = summary(fixture, scope.ownerId)
                assertEquals(1, summary.count, "a refusal the user has not dealt with is not a success")
                assertTrue(summary.hasRejected, "the server refused it for good")
            }
        }

    @Test
    fun `a refusal beside ordinary work is a refusal, and both are counted`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val queued = SyncReliabilitySeed.patch(scope, "waiting")
                fixture.db.syncOutboxDao().insert(queued)
                fixture.db.syncOutboxDao().markFailed(
                    id = queued.patchId,
                    error = "server busy",
                    nextAttemptAt = 10_000L,
                )
                val refused = SyncReliabilitySeed.patch(scope, "refused")
                fixture.db.syncDeadLetterDao().insert(
                    shelved(refused).copy(patchId = SyncDeadLetterEntity.rejectedKey(refused.patchId)),
                )

                val summary = summary(fixture, scope.ownerId)
                assertEquals(2, summary.count)
                assertTrue(summary.hasRejected)
            }
        }

    @Test
    fun `an inbound event is neither this device's work nor a refusal`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                fixture.db.syncDeadLetterDao().insert(
                    shelved(SyncReliabilitySeed.patch(scope, "incoming")).copy(patchId = "pull:incoming"),
                )

                val summary = summary(fixture, scope.ownerId)
                assertEquals(0, summary.count)
                assertFalse(summary.hasRejected)
            }
        }

    @Test
    fun `another account's work is neither this account's work nor its refusal`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val theirs = SyncReliabilitySeed.patch(SyncReliabilitySeed.otherScope, "theirs")
                fixture.db.syncOutboxDao().insert(theirs)
                fixture.db.syncOutboxDao().markFailed(
                    id = theirs.patchId,
                    error = "server busy",
                    nextAttemptAt = 10_000L,
                )
                fixture.db.syncDeadLetterDao().insert(
                    shelved(theirs).copy(patchId = SyncDeadLetterEntity.rejectedKey(theirs.patchId)),
                )

                val summary = summary(fixture, scope.ownerId)
                assertEquals(0, summary.count, "another account's work is not this account's work")
                assertFalse(summary.hasRejected)
            }
        }

    private suspend fun summary(
        fixture: SyncReliabilityFixture,
        ownerId: String,
    ): PendingSyncSummary = fixture.db.syncDeadLetterDao().pendingSummary(ownerId, fixture.db.syncOutboxDao())

    private fun shelved(patch: SyncOutboxEntity) =
        SyncDeadLetterEntity(
            patchId = patch.patchId,
            ownerId = patch.ownerId,
            profileId = patch.profileId,
            entityId = patch.entityId,
            entityType = patch.entityType,
            payload = patch.payload,
            createdAt = patch.createdAt,
            failedAt = 2,
            attempts = 10,
            lastError = "busy",
        )
}
