package com.singularity.todo.core.sync

import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A change the server refused for good.
 *
 * The contract these tests pin is the one in ADR
 * `2026-12-21-a-terminally-rejected-change-is-kept-and-never-resent`: a terminal
 * rejection is neither a retry nor a loss. The change is kept — payload, owner,
 * profile and reason — it is never sent again by itself, and the user is told about
 * it until they act.
 */
@Tag("slow")
@Tag("slow:data")
class SyncTerminalRejectionTest {
    @Test
    fun `a change the server refuses for good is kept with its owner, profile and reason`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val patch = SyncReliabilitySeed.patch(scope, "refused")
                fixture.db.syncOutboxDao().insert(patch)
                val api =
                    FakeSyncApiClient(
                        BatchPushResponse(listOf(PatchResult(patch.patchId, ok = false, error = "too_old"))),
                    )

                fixture.engine(this, api, MutableClock(), active = scope).syncOnce()

                val rejected = fixture.db.syncDeadLetterDao().rejectedForOwner(scope.ownerId)
                assertEquals(1, rejected.size, "the refused change is kept, not thrown away")
                val row = rejected.single()
                assertEquals(SyncDeadLetterEntity.rejectedKey(patch.patchId), row.patchId)
                assertEquals(scope.ownerId, row.ownerId)
                assertEquals(scope.profileId, row.profileId)
                assertEquals(patch.entityId, row.entityId)
                assertEquals(patch.entityType, row.entityType)
                assertEquals(patch.payload, row.payload, "the payload is the user's data")
                assertEquals("too_old", row.lastError, "the reason the server gave is kept")
                assertEquals(
                    0,
                    fixture.db.syncOutboxDao().countForOwner(scope.ownerId),
                    "the queue does not keep a patch the server refused",
                )
            }
        }

    @Test
    fun `a refused change is not sent again and does not come back by itself`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val patch = SyncReliabilitySeed.patch(scope, "refused")
                fixture.db.syncOutboxDao().insert(patch)
                val refusing =
                    FakeSyncApiClient(
                        BatchPushResponse(listOf(PatchResult(patch.patchId, ok = false, error = "not_found"))),
                    )
                val clock = MutableClock()
                val engine = fixture.engine(this, refusing, clock, active = scope)
                engine.syncOnce()

                // The next cycle reaches the server and the server would take it —
                // but the refused bytes are not offered again, and the shelf does not
                // put them back on the queue.
                val accepting = FakeSyncApiClient(BatchPushResponse(emptyList()))
                val second = fixture.engine(this, accepting, clock, active = scope)
                second.syncOnce()

                assertTrue(
                    accepting.pushCalls.isEmpty(),
                    "a refused change must not be offered to the server again",
                )
                assertEquals(
                    0,
                    fixture.db.syncOutboxDao().countForOwner(scope.ownerId),
                    "and it must not be put back on the queue",
                )
                assertEquals(
                    1,
                    fixture.db
                        .syncDeadLetterDao()
                        .rejectedForOwner(scope.ownerId)
                        .size,
                    "it waits for the user on the shelf",
                )
            }
        }

    @Test
    fun `a refused change is visible as unsent work and survives a restart`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val patch = SyncReliabilitySeed.patch(scope, "refused")
                fixture.db.syncOutboxDao().insert(patch)
                val api =
                    FakeSyncApiClient(
                        BatchPushResponse(listOf(PatchResult(patch.patchId, ok = false, error = "shadow_mismatch"))),
                    )
                val engine = fixture.engine(this, api, MutableClock(), active = scope)
                engine.syncOnce()

                assertEquals(
                    SyncEngineStatus.ChangeRejected,
                    engine.status.value,
                    "the user is told that a change of theirs is not on the server",
                )
                val pending =
                    fixture
                        .db
                        .syncOutboxDao()
                        .watchPendingDocuments(scope.ownerId)
                        .first()
                assertEquals(
                    setOf(PendingSyncDocumentKey(patch.entityType, patch.entityId)),
                    pending.mapTo(mutableSetOf()) { PendingSyncDocumentKey(it.entityType, it.entityId) },
                    "the document itself carries the mark that it is not on the server",
                )
                assertTrue(pending.any { it.rejected }, "and the mark says the change was refused")

                fixture.restart()

                assertEquals(
                    1,
                    fixture.db
                        .syncDeadLetterDao()
                        .rejectedForOwner(scope.ownerId)
                        .size,
                    "a restart does not lose the refusal",
                )
            }
        }

    @Test
    fun `a newer edit of the same document replaces the refusal`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val refused = SyncReliabilitySeed.patch(scope, "refused")
                fixture.db.syncOutboxDao().insert(refused)
                val refusing =
                    FakeSyncApiClient(
                        BatchPushResponse(listOf(PatchResult(refused.patchId, ok = false, error = "too_large"))),
                    )
                fixture.engine(this, refusing, MutableClock(), active = scope).syncOnce()
                assertEquals(
                    1,
                    fixture.db
                        .syncDeadLetterDao()
                        .rejectedForOwner(scope.ownerId)
                        .size,
                )

                // The user edits the document again: a newer patch for the same
                // document, which the server takes.
                val newer = patchFor(scope, "newer", refused.entityId)
                fixture.db.syncOutboxDao().insert(newer)
                val accepting =
                    FakeSyncApiClient(BatchPushResponse(listOf(PatchResult(newer.patchId, ok = true))))
                fixture.engine(this, accepting, MutableClock(), active = scope).syncOnce()

                assertEquals(
                    0,
                    fixture.db
                        .syncDeadLetterDao()
                        .rejectedForOwner(scope.ownerId)
                        .size,
                    "the user's newer edit answered the refusal",
                )
                assertEquals(0, fixture.db.syncOutboxDao().countForOwner(scope.ownerId))
            }
        }

    private fun patchFor(
        scope: SyncScope,
        patchId: String,
        entityId: String,
    ): SyncOutboxEntity {
        val document =
            DeltaPatch(
                patchId = patchId,
                entityId = entityId,
                entityType = DocType.Task,
                baseVersion = 0,
            )
        return SyncOutboxEntity(
            patchId = document.patchId,
            entityId = document.entityId,
            entityType = document.entityType.key,
            ownerId = scope.ownerId,
            profileId = scope.profileId,
            payload = StableJson.encodeToString(document),
            createdAt = 1L,
        )
    }
}
