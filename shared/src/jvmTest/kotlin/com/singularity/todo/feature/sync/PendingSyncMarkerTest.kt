package com.singularity.todo.feature.sync

import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.sync.BatchPushResponse
import com.singularity.todo.core.sync.DeltaPatch
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.FakeSyncApiClient
import com.singularity.todo.core.sync.PatchResult
import com.singularity.todo.core.sync.PendingSyncDocumentKey
import com.singularity.todo.core.sync.SyncDeadLetterEntity
import com.singularity.todo.core.sync.SyncOutboxEntity
import com.singularity.todo.core.sync.SyncReliabilityFixture
import com.singularity.todo.core.sync.SyncReliabilitySeed
import com.singularity.todo.core.sync.SyncScope
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("slow")
@Tag("slow:data")
class PendingSyncMarkerTest {
    @Test
    fun `outbox and outbound shelf mark documents until the server accepts their changes`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val patches =
                    DocType.entries.map { type ->
                        patch(if (type.isAccountScoped) scope.accountScope() else scope, type, type.key)
                    }
                patches.forEachIndexed { index, patch ->
                    if (index % 2 == 0) {
                        fixture.db.syncOutboxDao().insert(patch)
                    } else {
                        fixture.db.syncDeadLetterDao().insert(shelved(patch))
                    }
                }
                val inbound = shelved(patch(scope, DocType.Task, "incoming")).copy(patchId = "pull:incoming")
                fixture.db.syncDeadLetterDao().insert(inbound)
                val other = shelved(patch(SyncReliabilitySeed.otherScope, DocType.Task, "other"))
                fixture.db.syncDeadLetterDao().insert(other)
                val expected = patches.map { PendingSyncDocumentKey(it.entityType, it.entityId) }.toSet()
                fixture.engine(this, FakeSyncApiClient(), MutableClock(), active = scope).use { engine ->
                    val pending = engine.pendingSync.first()
                    assertEquals(expected, pending.documents)
                    assertTrue(pending.hasPending)
                    assertTrue(pending.hasRejected)
                }
                fixture.restart()
                val api = FakeSyncApiClient(BatchPushResponse(patches.map { PatchResult(it.patchId, ok = true) }))
                fixture.engine(this, api, MutableClock(), active = scope).use { engine ->
                    assertEquals(expected, engine.pendingSync.first().documents)
                    engine.syncOnce()
                    val accepted = engine.pendingSync.first { it.documents.isEmpty() }
                    assertFalse(accepted.hasPending)
                    assertFalse(accepted.hasRejected)
                }
                assertEquals(
                    setOf(inbound, other),
                    fixture.db
                        .syncDeadLetterDao()
                        .getAll()
                        .toSet(),
                )
            }
        }

    @Test
    fun `another profile and an unassigned legacy row do not mark a document in this profile`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                fixture.db.syncOutboxDao().insert(patch(SyncReliabilitySeed.defaultScope, DocType.Task, "same"))
                fixture.db.syncDeadLetterDao().insert(shelved(patch(scope.accountScope(), DocType.Task, "legacy")))
                fixture.engine(this, FakeSyncApiClient(), MutableClock(), active = scope).use { engine ->
                    val pending = engine.pendingSync.first()
                    assertTrue(pending.documents.isEmpty())
                    assertTrue(pending.hasPending)
                }
            }
        }

    @Test
    fun `accepting one of two changes keeps the marker until the last change is accepted`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val clock = MutableClock()
                val first = patch(scope, DocType.Task, "same", "first")
                val last = patch(scope, DocType.Task, "same", "last").copy(nextAttemptAt = clock.millis + 100)
                fixture.db.syncOutboxDao().insertAll(listOf(first, last))
                val api = FakeSyncApiClient(BatchPushResponse(listOf(PatchResult(first.patchId, ok = true))))
                fixture.engine(this, api, clock, active = scope).use { engine ->
                    val marker = setOf(PendingSyncDocumentKey(DocType.Task.key, "same"))
                    assertEquals(marker, engine.pendingSync.first().documents)
                    engine.syncOnce()
                    assertEquals(marker, engine.pendingSync.first().documents)
                    clock.advanceBy(100)
                    api.pushResponses += BatchPushResponse(listOf(PatchResult(last.patchId, ok = true)))
                    engine.syncOnce()
                    assertTrue(
                        engine.pendingSync
                            .first { it.documents.isEmpty() }
                            .documents
                            .isEmpty(),
                    )
                }
            }
        }

    private fun patch(
        scope: SyncScope,
        type: DocType,
        id: String,
        patchId: String = "patch-$id",
    ): SyncOutboxEntity {
        val patch =
            DeltaPatch(
                patchId = patchId,
                entityId = id,
                entityType = type,
                baseVersion = 0,
                profileId = scope.profileId,
            )
        return SyncOutboxEntity(
            patchId = patch.patchId,
            ownerId = scope.ownerId,
            profileId = scope.profileId,
            entityId = patch.entityId,
            entityType = type.key,
            payload = StableJson.encodeToString(patch),
            createdAt = 1,
        )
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
            failedAt = 2,
            attempts = 10,
            lastError = "busy",
        )
}
