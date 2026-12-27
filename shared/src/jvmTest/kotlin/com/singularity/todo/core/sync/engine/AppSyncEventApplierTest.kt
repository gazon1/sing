package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.sync.DocType
import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.HlcTimestamp
import io.github.gazon1.syncengine.contract.SyncEvent
import io.github.gazon1.syncengine.contract.SyncEventKind
import io.github.gazon1.syncengine.contract.SyncScopeLease
import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Tag
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import com.singularity.todo.core.sync.SyncScope as AppSyncScope

/**
 * The applier of the pulled events.
 *
 * ## What is at stake
 *
 * The engine decides what the outcome of one event means for the cursor: an applied,
 * skipped or superseded event lets the cursor advance, and every other outcome holds
 * it. So the applier's answer is a promise about the user's data — "this change is in
 * the local state" or "this change is not, and will be offered again".
 *
 * Two of the outcomes are about the app and not about the engine:
 *
 * - a **stale lease** must leave the state exactly as it was. The lease is the
 *   incarnation of the scope, and a write under a lease that no longer holds is a
 *   write into a profile that was deleted or an account that was switched away from;
 * - a **document this build cannot read** must hold the cursor. The server still
 *   holds the change, and nobody will send it again, so advancing would lose it.
 *
 * The tests below are made against the real database, because the lease is a fact
 * about the database's rows and a fake would only prove that the fake agrees with
 * itself.
 */
@Tag("slow")
@Tag("slow:data")
class AppSyncEventApplierTest {
    private lateinit var fixture: DatabaseTestFixture
    private lateinit var db: AppDatabase
    private lateinit var issuer: SyncScopeLeaseIssuer
    private lateinit var sink: FakeSink

    @BeforeTest
    fun setUp() {
        fixture = DatabaseTestFixture.inMemory()
        db = fixture.database()
        issuer = SyncScopeLeaseIssuer(db.syncStateDao())
        sink = FakeSink()
    }

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `a document that arrives is written and applied`() =
        runTest {
            val applier = applier()

            val outcome = applier.apply(engineScope(), lease(), taskEvent())

            assertEquals(ApplyOutcome.Applied, outcome)
            val written = sink.upserts.single()
            assertEquals(DocType.Task, written.type)
            assertEquals("task-1", written.documentId)
            assertEquals("buy milk", written.row["title"].toString().trim('"'))
            assertEquals(AppSyncScope(ownerId = OWNER, profileId = PROFILE), written.scope)
        }

    @Test
    fun `a delete removes the document`() =
        runTest {
            val applier = applier()

            val outcome =
                applier.apply(
                    engineScope(),
                    lease(),
                    taskEvent(kind = SyncEventKind.DELETED, payload = null),
                )

            assertEquals(ApplyOutcome.Applied, outcome)
            assertEquals(DocType.Task, sink.deletes.single().first)
            assertEquals("task-1", sink.deletes.single().second)
            assertTrue(sink.upserts.isEmpty())
        }

    @Test
    fun `a lease that no longer holds writes nothing`() =
        runTest {
            val applier = applier()
            val lease = lease()
            // The switch: the account's incarnation moves on, so the lease minted
            // before it does not hold any more.
            db.syncStateDao().rotateOwnerIncarnation(OWNER)

            val outcome = applier.apply(engineScope(), lease, taskEvent())

            assertEquals(ApplyOutcome.ScopeGone, outcome)
            assertTrue(sink.upserts.isEmpty())
        }

    @Test
    fun `an event of a newer protocol is not applied`() =
        runTest {
            val applier = applier()

            val outcome =
                applier.apply(
                    engineScope(),
                    lease(),
                    taskEvent(protocolVersion = 99),
                )

            assertTrue(outcome is ApplyOutcome.Unsupported)
            assertTrue(sink.upserts.isEmpty())
        }

    @Test
    fun `an event of a document type this build does not know is not applied`() =
        runTest {
            val applier = applier()

            val outcome =
                applier.apply(
                    engineScope(),
                    lease(),
                    taskEvent(documentType = "calendar_event"),
                )

            assertTrue(outcome is ApplyOutcome.Unsupported)
            assertTrue(sink.upserts.isEmpty())
        }

    @Test
    fun `an event that carries no document is corrupt`() =
        runTest {
            val applier = applier()

            val outcome =
                applier.apply(
                    engineScope(),
                    lease(),
                    taskEvent(payload = null),
                )

            assertTrue(outcome is ApplyOutcome.Corrupt)
            assertTrue(sink.upserts.isEmpty())
        }

    @Test
    fun `a document that does not decode is corrupt and not a transient failure`() =
        runTest {
            val applier = applier()
            sink.failure = SerializationException("the payload does not decode")

            val outcome = applier.apply(engineScope(), lease(), taskEvent())

            assertTrue(outcome is ApplyOutcome.Corrupt)
        }

    @Test
    fun `a write that did not happen is a transient failure`() =
        runTest {
            val applier = applier()
            sink.failure = IllegalStateException("the disk is full")

            val outcome = applier.apply(engineScope(), lease(), taskEvent())

            assertTrue(outcome is ApplyOutcome.RetryableFailure)
        }

    // ── the fixtures ──────────────────────────────────────────────────────────

    private fun applier(): AppSyncEventApplier =
        AppSyncEventApplier(
            database = db,
            leases = issuer,
            documents = sink,
        )

    /**
     * The lease of the scope, minted against a profile that is really there.
     */
    private suspend fun lease(): SyncScopeLease {
        db.profileDao().upsert(profileRow(PROFILE))
        return checkNotNull(issuer.mint(engineScope()))
    }

    private fun taskEvent(
        documentType: String = "task",
        kind: SyncEventKind = SyncEventKind.UPDATED,
        payload: SyncValue? =
            SyncValue.ObjectValue(
                mapOf(
                    "id" to SyncValue.Text("task-1"),
                    "title" to SyncValue.Text("buy milk"),
                ),
            ),
        protocolVersion: Int = 1,
    ): SyncEvent =
        SyncEvent(
            eventId = "lsn-1",
            documentType = documentType,
            documentId = "task-1",
            version = 1L,
            kind = kind,
            timestamp = HlcTimestamp(physicalTimeMillis = 1_700_000_000_000, logicalCounter = 1, nodeId = "node-1"),
            payload = payload,
            protocolVersion = protocolVersion,
            profileId = PROFILE,
        )

    /**
     * The write path, reduced to what the applier asks of it.
     */
    private class FakeSink : PulledDocumentSink {
        data class Written(val type: DocType, val documentId: String, val row: JsonObject, val scope: AppSyncScope)

        val upserts = mutableListOf<Written>()
        val deletes = mutableListOf<Pair<DocType, String>>()

        /** The failure the next write meets, or null for a write that lands. */
        var failure: Throwable? = null

        override suspend fun upsert(
            type: DocType,
            documentId: String,
            row: JsonObject,
            scope: AppSyncScope,
        ): Result<Unit> {
            upserts += Written(type, documentId, row, scope)
            return failure?.let { Result.failure(it) } ?: Result.success(Unit)
        }

        override suspend fun delete(
            type: DocType,
            documentId: String,
        ): Result<Unit> {
            deletes += type to documentId
            return failure?.let { Result.failure(it) } ?: Result.success(Unit)
        }
    }
}
