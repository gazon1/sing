package com.singularity.todo.core.sync.engine

import androidx.room3.executeSQL
import androidx.room3.useWriterConnection
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import io.github.gazon1.syncengine.contract.DeadLetterKind
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncDeadLetterRecord
import io.github.gazon1.syncengine.contract.SyncInFlightMarker
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The storage port against a real Room database.
 *
 * Every case here runs against the app's own database — the same tables, the same
 * transactions, the same guards — because the thing under test is the atomicity and
 * the scoping of the adapter, and a fake proves neither.
 */
@Tag("slow")
@Tag("slow:data")
class RoomSyncStorageTest {
    private lateinit var fixture: DatabaseTestFixture
    private lateinit var db: AppDatabase
    private lateinit var leases: SyncScopeLeaseIssuer
    private lateinit var storage: RoomSyncStorage

    @BeforeTest
    fun setUp() {
        fixture = DatabaseTestFixture.inMemory()
        db = fixture.database()
        leases = SyncScopeLeaseIssuer(db.syncStateDao())
        storage = RoomSyncStorage(db, leases)
    }

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `the enqueue writes the outbox row and the shadow marker together`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()

            storage.enqueueWithShadow(
                engineOutbox(scope, enginePatch("patch-1")),
                engineShadow(scope, inFlightPatchId = "patch-1"),
            )

            val row = db.syncOutboxDao().getByPatchId("patch-1")
            assertNotNull(row)
            assertEquals(OWNER, row.ownerId)
            assertEquals(PROFILE, row.profileId)
            val shadow = db.syncShadowDao().get(OWNER, PROFILE, "task", "doc-1")
            assertNotNull(shadow)
            assertEquals("patch-1", shadow.inFlightPatchId)
        }

    @Test
    fun `an injected failure commits neither the outbox row nor the shadow marker`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            db.useWriterConnection { connection ->
                connection.executeSQL(
                    "CREATE TRIGGER boom BEFORE INSERT ON sync_shadow BEGIN SELECT RAISE(ABORT, 'boom'); END;",
                )
            }
            val scope = engineScope()

            val failure =
                runCatching {
                    storage.enqueueWithShadow(
                        engineOutbox(scope, enginePatch("patch-1")),
                        engineShadow(scope, inFlightPatchId = "patch-1"),
                    )
                }.exceptionOrNull()

            assertNotNull(failure)
            assertNull(db.syncOutboxDao().getByPatchId("patch-1"))
            assertNull(db.syncShadowDao().get(OWNER, PROFILE, "task", "doc-1"))
        }

    @Test
    fun `a claim takes the scope's rows and the account scope's rows and nothing else`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            storage.enqueueWithShadow(
                engineOutbox(scope, enginePatch("patch-profile")),
                engineShadow(scope, documentId = "doc-profile", inFlightPatchId = "patch-profile"),
            )
            storage.enqueueWithShadow(
                engineOutbox(accountScope(), enginePatch("patch-account", documentId = "doc-account")),
                engineShadow(accountScope(), documentId = "doc-account", inFlightPatchId = "patch-account"),
            )
            storage.enqueueWithShadow(
                engineOutbox(engineScope(OTHER_OWNER), enginePatch("patch-other")),
                engineShadow(engineScope(OTHER_OWNER), documentId = "doc-other", inFlightPatchId = "patch-other"),
            )
            val lease = leases.mint(scope)
            assertNotNull(lease)

            val claimed =
                storage.claimOutbox(
                    scope = scope,
                    limit = 10,
                    nowEpochMillis = 0,
                    includeSameOwnerAccountScope = true,
                    lease = lease,
                )

            assertEquals(setOf("patch-profile", "patch-account"), claimed.map { it.patch.patchId }.toSet())
            assertEquals(accountScope(), claimed.first { it.patch.patchId == "patch-account" }.scope)
        }

    @Test
    fun `a claim without the account scope leaves the account scope's rows alone`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            storage.enqueueWithShadow(
                engineOutbox(accountScope(), enginePatch("patch-account", documentId = "doc-account")),
                engineShadow(accountScope(), documentId = "doc-account", inFlightPatchId = "patch-account"),
            )
            val lease = leases.mint(scope)
            assertNotNull(lease)

            val claimed =
                storage.claimOutbox(
                    scope = scope,
                    limit = 10,
                    nowEpochMillis = 0,
                    includeSameOwnerAccountScope = false,
                    lease = lease,
                )

            assertTrue(claimed.isEmpty())
            assertNull(db.syncOutboxDao().getByPatchId("patch-account")?.claimToken)
        }

    @Test
    fun `a stale lease claims nothing`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            storage.enqueueWithShadow(
                engineOutbox(scope, enginePatch("patch-1")),
                engineShadow(scope, inFlightPatchId = "patch-1"),
            )
            val lease = leases.mint(scope)
            assertNotNull(lease)
            // The account switched: the incarnation moved on and the lease with it.
            db.syncStateDao().rotateOwnerIncarnation(OWNER)

            val claimed =
                storage.claimOutbox(
                    scope = scope,
                    limit = 10,
                    nowEpochMillis = 0,
                    includeSameOwnerAccountScope = true,
                    lease = lease,
                )

            assertTrue(claimed.isEmpty())
            assertNull(db.syncOutboxDao().getByPatchId("patch-1")?.claimToken)
        }

    @Test
    fun `an accepted outcome promotes the pending state and takes the row off the queue`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            storage.enqueueWithShadow(
                engineOutbox(scope, enginePatch("patch-1")),
                engineShadow(
                    scope,
                    inFlightPatchId = "patch-1",
                    inFlightFields = mapOf("title" to SyncValue.Text("new")),
                ),
            )
            val lease = leases.mint(scope)
            assertNotNull(lease)
            val claimed =
                storage.claimOutbox(
                    scope = scope,
                    limit = 10,
                    nowEpochMillis = 0,
                    includeSameOwnerAccountScope = false,
                    lease = lease,
                )
            assertEquals(1, claimed.size)

            storage.settlePushOutcomes(
                scope = scope,
                outcomes = listOf(PushOutcome.Accepted("patch-1", serverVersion = 7)),
                expectedInFlightMarkers = mapOf("patch-1" to SyncInFlightMarker("patch-1")),
                recordScopes = mapOf("patch-1" to scope),
                lease = lease,
            )

            assertNull(db.syncOutboxDao().getByPatchId("patch-1"))
            val shadow = storage.loadShadow(scope, "task", "doc-1")
            assertNotNull(shadow)
            assertEquals(mapOf("title" to SyncValue.Text("new")), shadow.confirmedFields)
            assertNull(shadow.inFlightPatchId)
            assertEquals(7L, db.syncShadowDao().get(OWNER, PROFILE, "task", "doc-1")?.serverVersion)
        }

    @Test
    fun `cached acceptances cannot replace an equal or newer confirmed shadow`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            val lease = checkNotNull(leases.mint(scope))
            val latest = mapOf("title" to SyncValue.Text("from pull"))
            for (revision in listOf(1L, 3L, null)) {
                val patchId = "cached-$revision"
                storage.enqueueWithShadow(
                    engineOutbox(scope, enginePatch(patchId)),
                    engineShadow(
                        scope,
                        confirmedVersion = 3L,
                        confirmedFields = latest,
                        inFlightPatchId = patchId,
                        inFlightFields = mapOf("title" to SyncValue.Text("older push")),
                    ),
                )
                assertEquals(
                    patchId,
                    storage
                        .claimOutbox(scope, 1, 0L, false, lease)
                        .single()
                        .patch.patchId,
                )

                storage.settlePushOutcomes(
                    scope = scope,
                    outcomes = listOf(PushOutcome.Accepted(patchId, serverVersion = revision)),
                    expectedInFlightMarkers = mapOf(patchId to SyncInFlightMarker(patchId)),
                    recordScopes = mapOf(patchId to scope),
                    lease = lease,
                )

                assertEquals(
                    engineShadow(scope, confirmedVersion = 3L, confirmedFields = latest),
                    storage.loadShadow(scope, "task", "doc-1"),
                )
                assertNull(db.syncOutboxDao().getByPatchId(patchId))
            }
        }

    @Test
    fun `a settlement whose marker does not match changes nothing`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            storage.enqueueWithShadow(
                engineOutbox(scope, enginePatch("patch-1")),
                engineShadow(scope, inFlightPatchId = "patch-2"),
            )
            val lease = leases.mint(scope)
            assertNotNull(lease)

            storage.settlePushOutcomes(
                scope = scope,
                outcomes = listOf(PushOutcome.Accepted("patch-1", serverVersion = 7)),
                expectedInFlightMarkers = mapOf("patch-1" to SyncInFlightMarker("patch-1")),
                recordScopes = mapOf("patch-1" to scope),
                lease = lease,
            )

            // The row is still queued and the marker still belongs to the other patch.
            assertNotNull(db.syncOutboxDao().getByPatchId("patch-1"))
            assertEquals("patch-2", storage.loadShadow(scope, "task", "doc-1")?.inFlightPatchId)
        }

    @Test
    fun `a settlement under a stale lease changes nothing`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            storage.enqueueWithShadow(
                engineOutbox(scope, enginePatch("patch-1")),
                engineShadow(scope, inFlightPatchId = "patch-1"),
            )
            val lease = leases.mint(scope)
            assertNotNull(lease)
            db.syncStateDao().rotateOwnerIncarnation(OWNER)

            storage.settlePushOutcomes(
                scope = scope,
                outcomes = listOf(PushOutcome.Accepted("patch-1", serverVersion = 7)),
                expectedInFlightMarkers = mapOf("patch-1" to SyncInFlightMarker("patch-1")),
                recordScopes = mapOf("patch-1" to scope),
                lease = lease,
            )

            assertNotNull(db.syncOutboxDao().getByPatchId("patch-1"))
            assertEquals("patch-1", storage.loadShadow(scope, "task", "doc-1")?.inFlightPatchId)
        }

    @Test
    fun `a dead letter keeps the scope the record was made in`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            storage.enqueueWithShadow(
                engineOutbox(scope, enginePatch("patch-1")),
                engineShadow(scope, inFlightPatchId = "patch-1"),
            )
            val lease = leases.mint(scope)
            assertNotNull(lease)
            storage.claimOutbox(
                scope = scope,
                limit = 10,
                nowEpochMillis = 0,
                includeSameOwnerAccountScope = false,
                lease = lease,
            )

            val shelved =
                storage.shelve(
                    scope = scope,
                    record =
                        SyncDeadLetterRecord(
                            scope = scope,
                            operationId = "patch-1",
                            kind = DeadLetterKind.RETRY_BUDGET_EXHAUSTED,
                            reasonCode = "server_busy",
                            createdAtEpochMillis = 5L,
                            documentType = "task",
                            documentId = "doc-1",
                            attempts = 5,
                        ),
                    lease = lease,
                )

            assertTrue(shelved)
            assertNull(db.syncOutboxDao().getByPatchId("patch-1"))
            val row = db.syncDeadLetterDao().getByPatchId("patch-1")
            assertNotNull(row)
            assertEquals(OWNER, row.ownerId)
            assertEquals(PROFILE, row.profileId)
            assertEquals(5, row.attempts)
        }

    @Test
    fun `a dead letter of a patch whose marker moved on is refused`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            storage.enqueueWithShadow(
                engineOutbox(scope, enginePatch("patch-1")),
                engineShadow(scope, inFlightPatchId = "patch-2"),
            )
            val lease = leases.mint(scope)
            assertNotNull(lease)
            storage.claimOutbox(
                scope = scope,
                limit = 10,
                nowEpochMillis = 0,
                includeSameOwnerAccountScope = false,
                lease = lease,
            )

            val shelved =
                storage.shelve(
                    scope = scope,
                    record =
                        SyncDeadLetterRecord(
                            scope = scope,
                            operationId = "patch-1",
                            kind = DeadLetterKind.RETRY_BUDGET_EXHAUSTED,
                            reasonCode = "server_busy",
                            createdAtEpochMillis = 5L,
                            documentType = "task",
                            documentId = "doc-1",
                            attempts = 5,
                        ),
                    lease = lease,
                )

            assertFalse(shelved)
            assertNotNull(db.syncOutboxDao().getByPatchId("patch-1"))
            assertNull(db.syncDeadLetterDao().getByPatchId("patch-1"))
        }

    @Test
    fun `the release gives the claim back and leaves the row on the queue`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            storage.enqueueWithShadow(
                engineOutbox(scope, enginePatch("patch-1")),
                engineShadow(scope, inFlightPatchId = "patch-1"),
            )
            val lease = leases.mint(scope)
            assertNotNull(lease)
            storage.claimOutbox(
                scope = scope,
                limit = 10,
                nowEpochMillis = 0,
                includeSameOwnerAccountScope = false,
                lease = lease,
            )
            assertNotNull(db.syncOutboxDao().getByPatchId("patch-1")?.claimToken)

            storage.releaseClaims(scope = scope, recordScopes = mapOf("patch-1" to scope), lease = lease)

            val row = db.syncOutboxDao().getByPatchId("patch-1")
            assertNotNull(row)
            assertNull(row.claimToken)
        }

    @Test
    fun `the same document id in two scopes never crosses`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            db.profileDao().upsert(profileRow(OTHER_PROFILE))
            storage.enqueueWithShadow(
                engineOutbox(engineScope(), enginePatch("patch-1", documentId = "doc-1")),
                engineShadow(engineScope(), documentId = "doc-1", inFlightPatchId = "patch-1"),
            )
            storage.enqueueWithShadow(
                engineOutbox(engineScope(profileId = OTHER_PROFILE), enginePatch("patch-2", documentId = "doc-1")),
                engineShadow(engineScope(profileId = OTHER_PROFILE), documentId = "doc-1", inFlightPatchId = "patch-2"),
            )

            val first = storage.loadShadow(engineScope(), "task", "doc-1")
            val second = storage.loadShadow(engineScope(profileId = OTHER_PROFILE), "task", "doc-1")

            assertEquals("patch-1", first?.inFlightPatchId)
            assertEquals("patch-2", second?.inFlightPatchId)
        }

    @Test
    fun `an inbound dead letter of another account is refused`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            db.profileDao().upsert(profileRow(FOREIGN_PROFILE, userId = OTHER_OWNER))
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)

            val shelved =
                storage.shelve(
                    scope = scope,
                    record = inboundDeadLetter(engineScope(OTHER_OWNER, FOREIGN_PROFILE), "doc-foreign"),
                    lease = lease,
                )

            assertFalse(shelved)
            // Nothing was written: not into the other account's shelf, not into ours.
            assertEquals(0, db.syncDeadLetterDao().countForOwner(OTHER_OWNER))
            assertEquals(0, db.syncDeadLetterDao().countForOwner(OWNER))
        }

    @Test
    fun `an inbound dead letter of another profile of the same owner is refused`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            db.profileDao().upsert(profileRow(OTHER_PROFILE))
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)

            val shelved =
                storage.shelve(
                    scope = scope,
                    record = inboundDeadLetter(engineScope(profileId = OTHER_PROFILE), "doc-other-profile"),
                    lease = lease,
                )

            assertFalse(shelved)
            assertEquals(0, db.syncDeadLetterDao().countForOwner(OWNER))
        }

    @Test
    fun `an inbound dead letter of the cycle's scope is shelved`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)

            val shelved =
                storage.shelve(
                    scope = scope,
                    record = inboundDeadLetter(scope, "doc-inbound"),
                    lease = lease,
                )

            assertTrue(shelved)
            val rows = db.syncDeadLetterDao().getAll()
            assertEquals(1, rows.size)
            assertEquals(OWNER, rows.single().ownerId)
            assertEquals(PROFILE, rows.single().profileId)
            assertEquals("doc-inbound", rows.single().entityId)
        }

    @Test
    fun `an account scoped inbound dead letter of the same owner is shelved`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)

            val shelved =
                storage.shelve(
                    scope = scope,
                    record = inboundDeadLetter(accountScope(), "doc-account"),
                    lease = lease,
                )

            assertTrue(shelved)
            val rows = db.syncDeadLetterDao().getAll()
            assertEquals(1, rows.size)
            assertEquals(OWNER, rows.single().ownerId)
            // The record keeps the scope it was made in: the account scope, not the profile.
            assertEquals("", rows.single().profileId)
        }

    @Test
    fun `an outbound dead letter of another account is refused`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            storage.enqueueWithShadow(
                engineOutbox(scope, enginePatch("patch-1")),
                engineShadow(scope, inFlightPatchId = "patch-1"),
            )
            val lease = leases.mint(scope)
            assertNotNull(lease)
            storage.claimOutbox(
                scope = scope,
                limit = 10,
                nowEpochMillis = 0,
                includeSameOwnerAccountScope = false,
                lease = lease,
            )

            val shelved =
                storage.shelve(
                    scope = scope,
                    record =
                        SyncDeadLetterRecord(
                            scope = engineScope(OTHER_OWNER, FOREIGN_PROFILE),
                            operationId = "patch-1",
                            kind = DeadLetterKind.RETRY_BUDGET_EXHAUSTED,
                            reasonCode = "server_busy",
                            createdAtEpochMillis = 5L,
                            documentType = "task",
                            documentId = "doc-1",
                            attempts = 5,
                        ),
                    lease = lease,
                )

            assertFalse(shelved)
            // The queued patch is untouched and the shelf is empty.
            assertNotNull(db.syncOutboxDao().getByPatchId("patch-1"))
            assertEquals(0, db.syncDeadLetterDao().countForOwner(OWNER))
            assertEquals(0, db.syncDeadLetterDao().countForOwner(OTHER_OWNER))
        }

    @Test
    fun `the same inbound dead letter delivered twice is one row`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)
            val record = inboundDeadLetter(scope, "doc-inbound", createdAt = 5L, attempts = 1)

            assertTrue(storage.shelve(scope = scope, record = record, lease = lease))
            assertTrue(storage.shelve(scope = scope, record = record, lease = lease))

            val rows = db.syncDeadLetterDao().getAll()
            assertEquals(1, rows.size)
            // The row keeps its first sighting's timestamps and counts the delivery.
            assertEquals(5L, rows.single().createdAt)
            assertEquals(2, rows.single().attempts)
        }

    @Test
    fun `a lease of one profile claims nothing of another profile of the same owner`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            db.profileDao().upsert(profileRow(OTHER_PROFILE))
            val other = engineScope(profileId = OTHER_PROFILE)
            storage.enqueueWithShadow(
                engineOutbox(other, enginePatch("patch-other")),
                engineShadow(other, inFlightPatchId = "patch-other"),
            )
            val lease = leases.mint(engineScope())
            assertNotNull(lease)

            val claimed =
                storage.claimOutbox(
                    scope = other,
                    limit = 10,
                    nowEpochMillis = 0,
                    includeSameOwnerAccountScope = true,
                    lease = lease,
                )

            assertTrue(claimed.isEmpty())
            // The other profile's row is still on the queue and nobody holds it.
            assertNotNull(db.syncOutboxDao().getByPatchId("patch-other"))
            assertNull(db.syncOutboxDao().getByPatchId("patch-other")?.claimToken)
        }

    @Test
    fun `a lease of one profile settles nothing of another profile of the same owner`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            db.profileDao().upsert(profileRow(OTHER_PROFILE))
            val other = engineScope(profileId = OTHER_PROFILE)
            storage.enqueueWithShadow(
                engineOutbox(other, enginePatch("patch-other")),
                engineShadow(other, inFlightPatchId = "patch-other"),
            )
            val lease = leases.mint(engineScope())
            assertNotNull(lease)

            storage.settlePushOutcomes(
                scope = other,
                outcomes = listOf(PushOutcome.Accepted("patch-other", serverVersion = 7)),
                expectedInFlightMarkers = mapOf("patch-other" to SyncInFlightMarker("patch-other")),
                recordScopes = mapOf("patch-other" to other),
                lease = lease,
            )

            // The queued patch of the other profile is untouched: no promotion, no
            // confirmed state, and the marker is still the one it was queued with.
            assertNotNull(db.syncOutboxDao().getByPatchId("patch-other"))
            assertEquals("patch-other", storage.loadShadow(other, "task", "doc-1")?.inFlightPatchId)
            assertNull(storage.loadShadow(other, "task", "doc-1")?.confirmedVersion)
        }

    @Test
    fun `a lease of one profile shelves nothing into another profile of the same owner`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            db.profileDao().upsert(profileRow(OTHER_PROFILE))
            val other = engineScope(profileId = OTHER_PROFILE)
            val lease = leases.mint(engineScope())
            assertNotNull(lease)

            val shelved =
                storage.shelve(
                    scope = other,
                    record = inboundDeadLetter(other, "doc-other-profile"),
                    lease = lease,
                )

            assertFalse(shelved)
            assertEquals(0, db.syncDeadLetterDao().countForOwner(OWNER))
        }

    @Test
    fun `the release does not give back the claim of another profile of the same owner`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            db.profileDao().upsert(profileRow(OTHER_PROFILE))
            val other = engineScope(profileId = OTHER_PROFILE)
            storage.enqueueWithShadow(
                engineOutbox(other, enginePatch("patch-other")),
                engineShadow(other, inFlightPatchId = "patch-other"),
            )
            val lease = leases.mint(engineScope())
            assertNotNull(lease)
            // The claim carries the very token of this cycle's lease: the release below
            // would clear it if the mapping were allowed to name the other profile.
            db.syncOutboxDao().claim(listOf("patch-other"), OWNER, lease.claimToken)
            assertNotNull(db.syncOutboxDao().getByPatchId("patch-other")?.claimToken)

            storage.releaseClaims(
                scope = engineScope(),
                recordScopes = mapOf("patch-other" to other),
                lease = lease,
            )

            assertNotNull(db.syncOutboxDao().getByPatchId("patch-other")?.claimToken)
        }

    /** An inbound dead letter: an event this device could not read. */
    private fun inboundDeadLetter(
        scope: SyncScope,
        documentId: String,
        createdAt: Long = 5L,
        attempts: Int = 1,
    ): SyncDeadLetterRecord =
        SyncDeadLetterRecord(
            scope = scope,
            operationId = "event-$documentId",
            kind = DeadLetterKind.UNREADABLE_INBOUND,
            reasonCode = "unreadable_event",
            createdAtEpochMillis = createdAt,
            documentType = "task",
            documentId = documentId,
            attempts = attempts,
        )

    private companion object {
        /** A profile of another account — its rows are another account's business. */
        const val FOREIGN_PROFILE: String = "profile-foreign"
    }
}
