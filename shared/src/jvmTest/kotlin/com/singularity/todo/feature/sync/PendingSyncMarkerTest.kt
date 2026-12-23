package com.singularity.todo.feature.sync

import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.sync.BatchPushResponse
import com.singularity.todo.core.sync.DeltaPatch
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.FakeSyncApiClient
import com.singularity.todo.core.sync.PatchResult
import com.singularity.todo.core.sync.PendingSyncDocumentKey
import com.singularity.todo.core.sync.SyncDeadLetterEntity
import com.singularity.todo.core.sync.SyncEngineStatus
import com.singularity.todo.core.sync.SyncOutboxEntity
import com.singularity.todo.core.sync.SyncReliabilityFixture
import com.singularity.todo.core.sync.SyncReliabilitySeed
import com.singularity.todo.core.sync.SyncScope
import com.singularity.todo.core.sync.withPending
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
                    // A shelved patch whose retry budget ran out is *returnable* work,
                    // not a refusal: the server was busy, and the next reachable cycle
                    // puts it back on the queue. Only a `reject:` row is a refusal.
                    assertFalse(pending.hasRejected)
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

    /**
     * A change the server merely refused to take **yet** is waiting, not refused.
     *
     * The row keeps its place on the queue and its next attempt time; nothing about
     * it says the server will never take it. Telling the user it was refused takes
     * their change out of the reach of the next cycle and their trust with it.
     */
    @Test
    fun `a queued change is pending and a failed attempt does not make it rejected`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val queued = patch(scope, DocType.Task, "waiting")
                fixture.db.syncOutboxDao().insert(queued)

                fixture.engine(this, FakeSyncApiClient(), MutableClock(), active = scope).use { engine ->
                    val before = engine.pendingSync.first()
                    assertTrue(before.hasPending, "a queued change is work the device still owes")
                    assertFalse(before.hasRejected, "a queued change is not a refusal")
                }

                fixture.db.syncOutboxDao().markFailed(
                    id = queued.patchId,
                    error = "server busy",
                    nextAttemptAt = 10_000L,
                )

                fixture.engine(this, FakeSyncApiClient(), MutableClock(), active = scope).use { engine ->
                    val after = engine.pendingSync.first()
                    assertTrue(after.hasPending, "a failed attempt leaves the change on the queue")
                    assertFalse(
                        after.hasRejected,
                        "the last error is a record of an attempt, not a classification of the change",
                    )
                    assertEquals(
                        setOf(PendingSyncDocumentKey(DocType.Task.key, "waiting")),
                        after.documents,
                    )
                    assertEquals(
                        SyncEngineStatus.Pending,
                        SyncEngineStatus.Idle.withPending(after),
                        "a change waiting for its retry is pending, not refused",
                    )
                }

                assertNotNull(
                    fixture.db.syncOutboxDao().getByPatchId(queued.patchId),
                    "a failed attempt must not delete the user's change",
                )
            }
        }

    /** A patch whose retry budget ran out is returnable work, not a refusal. */
    @Test
    fun `a shelved change whose retry budget ran out is pending`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                fixture.db.syncDeadLetterDao().insert(shelved(patch(scope, DocType.Task, "returnable")))

                fixture.engine(this, FakeSyncApiClient(), MutableClock(), active = scope).use { engine ->
                    val pending = engine.pendingSync.first()
                    assertTrue(pending.hasPending, "the change is still unsent")
                    assertFalse(
                        pending.hasRejected,
                        "the next reachable cycle returns it to the queue, so it was not refused",
                    )
                    assertEquals(
                        setOf(PendingSyncDocumentKey(DocType.Task.key, "returnable")),
                        pending.documents,
                    )
                    assertEquals(
                        SyncEngineStatus.Pending,
                        SyncEngineStatus.Idle.withPending(pending),
                        "an exhausted retry budget is not a refusal",
                    )
                }
            }
        }

    /** The one refusal: a patch the server turned down for good. */
    @Test
    fun `a terminally refused change is rejected`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                fixture.db.syncDeadLetterDao().insert(refused(patch(scope, DocType.Task, "refused")))

                fixture.engine(this, FakeSyncApiClient(), MutableClock(), active = scope).use { engine ->
                    val pending = engine.pendingSync.first()
                    assertTrue(pending.hasPending, "the change is still unsent")
                    assertTrue(pending.hasRejected, "the server refused it for good")
                    assertEquals(
                        setOf(PendingSyncDocumentKey(DocType.Task.key, "refused")),
                        pending.documents,
                    )
                    assertEquals(
                        SyncEngineStatus.ChangeRejected,
                        SyncEngineStatus.Idle.withPending(pending),
                    )
                }
            }
        }

    /** A document that holds both an ordinary change and a refusal is a refused document. */
    @Test
    fun `a refusal of one document survives beside an ordinary change of the same document`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                fixture.db.syncOutboxDao().insert(patch(scope, DocType.Task, "same", "patch-same"))
                fixture.db.syncDeadLetterDao().insert(refused(patch(scope, DocType.Task, "same", "patch-same")))

                fixture.engine(this, FakeSyncApiClient(), MutableClock(), active = scope).use { engine ->
                    val pending = engine.pendingSync.first()
                    assertTrue(pending.hasPending)
                    assertTrue(pending.hasRejected, "one refusal of the document is enough")
                    assertEquals(
                        setOf(PendingSyncDocumentKey(DocType.Task.key, "same")),
                        pending.documents,
                    )
                }
            }
        }

    /** An inbound event is not this device's outgoing work. */
    @Test
    fun `an inbound event is neither pending nor rejected`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                fixture.db.syncDeadLetterDao().insert(
                    shelved(patch(scope, DocType.Task, "incoming")).copy(patchId = "pull:incoming"),
                )

                fixture.engine(this, FakeSyncApiClient(), MutableClock(), active = scope).use { engine ->
                    val pending = engine.pendingSync.first()
                    assertTrue(pending.documents.isEmpty(), "an inbound event marks no document")
                    assertFalse(pending.hasPending, "an inbound event is not outgoing work")
                    assertFalse(pending.hasRejected)
                    assertEquals(SyncEngineStatus.Idle, SyncEngineStatus.Idle.withPending(pending))
                }
            }
        }

    /** Another account's work is neither this account's pending work nor its refusal. */
    @Test
    fun `another owner's change is not this owner's pending work`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                fixture.db.syncOutboxDao().insert(patch(SyncReliabilitySeed.otherScope, DocType.Task, "theirs"))
                fixture.db.syncDeadLetterDao().insert(
                    refused(patch(SyncReliabilitySeed.otherScope, DocType.Task, "theirs-refused")),
                )

                fixture.engine(this, FakeSyncApiClient(), MutableClock(), active = scope).use { engine ->
                    val pending = engine.pendingSync.first()
                    assertTrue(pending.documents.isEmpty())
                    assertFalse(pending.hasPending, "another account's queue is not this account's work")
                    assertFalse(pending.hasRejected)
                }
            }
        }

    /** Another profile's documents do not mark this profile's documents. */
    @Test
    fun `another profile's change does not mark this profile's documents`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                fixture.db.syncOutboxDao().insert(patch(SyncReliabilitySeed.defaultScope, DocType.Task, "theirs"))

                fixture.engine(this, FakeSyncApiClient(), MutableClock(), active = scope).use { engine ->
                    val pending = engine.pendingSync.first()
                    assertTrue(pending.documents.isEmpty(), "the other profile's document is not this one's")
                    assertTrue(pending.hasPending, "the owner still owes the server a change")
                    assertFalse(pending.hasRejected)
                }
            }
        }

    /** With nothing left to send, the device is idle. */
    @Test
    fun `removing the last outgoing change returns the device to idle`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val queued = patch(scope, DocType.Task, "sent")
                fixture.db.syncOutboxDao().insert(queued)

                fixture.engine(this, FakeSyncApiClient(), MutableClock(), active = scope).use { engine ->
                    assertTrue(engine.pendingSync.first().hasPending)
                    fixture.db.syncOutboxDao().delete(queued.patchId)
                    val after = engine.pendingSync.first { it.documents.isEmpty() }
                    assertFalse(after.hasPending)
                    assertFalse(after.hasRejected)
                    assertEquals(SyncEngineStatus.Idle, SyncEngineStatus.Idle.withPending(after))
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

    /**
     * A shelved patch the server refused for good.
     *
     * The key is built with the entity's own function, so the key the query looks
     * for and the key the shelf is written under cannot drift apart.
     */
    private fun refused(patch: SyncOutboxEntity) =
        shelved(patch).copy(patchId = SyncDeadLetterEntity.rejectedKey(patch.patchId))
}
