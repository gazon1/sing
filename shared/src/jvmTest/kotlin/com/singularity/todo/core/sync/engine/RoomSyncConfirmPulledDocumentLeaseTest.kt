package com.singularity.todo.core.sync.engine

import androidx.room3.executeSQL
import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.ObservingDriver
import com.singularity.todo.core.database.WriteTransactionProbe
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.auth.OwnerRowIdResolver
import com.singularity.todo.feature.auth.OwnerScopedEraser
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncShadowConfirmation
import io.github.gazon1.syncengine.contract.SyncShadowConfirmationOutcome
import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The lease and the transaction the confirmation is written under.
 *
 * The two failures a confirmation has to survive are the scope that moved on and
 * the transaction that did not commit. Both are proved against a real database:
 * the first because the incarnation rows are the database's, the second because
 * only the database can roll back.
 */
@Tag("slow")
@Tag("slow:data")
class RoomSyncConfirmPulledDocumentLeaseTest {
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
    fun `a stale lease is refused and nothing is written`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)
            // The account switched: the incarnation moved on and the lease with it.
            db.syncStateDao().rotateOwnerIncarnation(OWNER)

            val outcome = storage.confirmPulledDocument(scope, confirmation(), lease)

            assertEquals(SyncShadowConfirmationOutcome.ScopeGone, outcome)
            assertNull(db.syncShadowDao().get(OWNER, PROFILE, "task", "doc-1"))
        }

    @Test
    fun `a lease of another account is refused`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val lease = leases.mint(engineScope(ownerId = OTHER_OWNER))
            assertNotNull(lease)

            val scope = engineScope()
            val outcome = storage.confirmPulledDocument(scope, confirmation(), lease)

            assertEquals(SyncShadowConfirmationOutcome.ScopeGone, outcome)
            assertNull(db.syncShadowDao().get(OWNER, PROFILE, "task", "doc-1"))
        }

    @Test
    fun `a deleted profile is refused`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)
            db.profileDao().deleteById(PROFILE)

            val outcome = storage.confirmPulledDocument(scope, confirmation(), lease)

            assertEquals(SyncShadowConfirmationOutcome.ScopeGone, outcome)
            assertNull(db.syncShadowDao().get(OWNER, PROFILE, "task", "doc-1"))
        }

    @Test
    fun `a recreated profile is a new incarnation and the old lease is refused`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)
            db.profileDao().deleteById(PROFILE)
            db.profileDao().upsert(profileRow(PROFILE))

            val outcome = storage.confirmPulledDocument(scope, confirmation(), lease)

            assertEquals(SyncShadowConfirmationOutcome.ScopeGone, outcome)
            assertNull(db.syncShadowDao().get(OWNER, PROFILE, "task", "doc-1"))
        }

    @Test
    fun `a confirmation queued behind profile recreation checks the lease inside its write`() =
        runTest {
            DatabaseTestFixture.onDisk().use { disk ->
                val lifecycleDatabase = disk.database()
                lifecycleDatabase.profileDao().upsert(profileRow(PROFILE))
                val scope = engineScope()
                val lifecycleLeases = SyncScopeLeaseIssuer(lifecycleDatabase.syncStateDao())
                val oldLease = assertNotNull(lifecycleLeases.mint(scope))
                val probe = WriteTransactionProbe()
                val pullDatabase = disk.anotherInstance(driver = ObservingDriver(disk.driver(), probe))
                assertNotNull(pullDatabase.profileDao().getById(PROFILE))
                probe.arm()
                val pullStorage = RoomSyncStorage(pullDatabase, SyncScopeLeaseIssuer(pullDatabase.syncStateDao()))

                val delayed =
                    lifecycleDatabase.withWriteTransaction {
                        lifecycleDatabase.profileDao().deleteById(PROFILE)
                        lifecycleDatabase.profileDao().upsert(profileRow(PROFILE))
                        async(start = CoroutineStart.UNDISPATCHED) {
                            pullStorage.confirmPulledDocument(scope, confirmation(), oldLease)
                        }.also {
                            probe.await()
                            assertTrue(probe.awaitNativeStep(2.seconds, 10.milliseconds), probe.contentionDiagnostic())
                        }
                    }

                assertEquals(SyncShadowConfirmationOutcome.ScopeGone, delayed.await())
                assertNull(pullStorage.loadShadow(scope, "task", "doc-1"))
            }
        }

    @Test
    fun `an account confirmation queued behind owner erasure leaves the new incarnation intact`() =
        runTest {
            DatabaseTestFixture.onDisk().use { disk ->
                val lifecycle = disk.database()
                lifecycle.profileDao().upsert(profileRow(PROFILE))
                val scope = engineScope()
                val target = accountScope()
                val resolver = SyncDocumentScopeResolver { _, _ -> target }
                val issuer = SyncScopeLeaseIssuer(lifecycle.syncStateDao())
                val storage = RoomSyncStorage(lifecycle, issuer, resolver)
                val stale = assertNotNull(issuer.mint(scope))
                assertEquals(
                    SyncShadowConfirmationOutcome.Confirmed,
                    storage.confirmPulledDocument(scope, confirmation(), stale),
                )

                val probe = WriteTransactionProbe()
                val reader = disk.anotherInstance(driver = ObservingDriver(disk.driver(), probe))
                val pull = RoomSyncStorage(reader, SyncScopeLeaseIssuer(reader.syncStateDao()), resolver)
                assertNotNull(pull.loadShadow(target, "task", "doc-1"))
                val pending = mapOf("title" to SyncValue.Text("new local edit"))
                val fresh =
                    engineShadow(
                        target,
                        confirmedVersion = 4L,
                        inFlightPatchId = "fresh-patch",
                        inFlightFields = pending,
                    )
                probe.arm()

                val queued =
                    lifecycle.withWriteTransaction {
                        OwnerScopedEraser(lifecycle).erase(OwnerRowIdResolver(lifecycle).resolve(UserId(OWNER)))
                        assertNull(storage.loadShadow(target, "task", "doc-1"))
                        val renewed = assertNotNull(issuer.mint(scope))
                        assertEquals(stale.profileToken, renewed.profileToken)
                        assertTrue(stale.ownerToken != renewed.ownerToken)
                        storage.enqueueWithShadow(engineOutbox(target, enginePatch("fresh-patch")), fresh)

                        async(start = CoroutineStart.UNDISPATCHED) {
                            pull.confirmPulledDocument(scope, confirmation(version = 9L), stale)
                        }.also {
                            probe.await()
                            assertTrue(probe.awaitNativeStep(2.seconds, 10.milliseconds), probe.contentionDiagnostic())
                        }
                    }

                assertEquals(SyncShadowConfirmationOutcome.ScopeGone, queued.await())
                assertEquals(fresh, pull.loadShadow(target, "task", "doc-1"))
                assertNull(pull.loadShadow(scope, "task", "doc-1"))
            }
        }

    @Test
    fun `a failed confirmation writes nothing and reports no outcome`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            db.useWriterConnection { connection ->
                connection.executeSQL(
                    "CREATE TRIGGER boom BEFORE INSERT ON sync_shadow BEGIN SELECT RAISE(ABORT, 'boom'); END;",
                )
            }
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)

            val failure =
                runCatching {
                    storage.confirmPulledDocument(scope, confirmation(), lease)
                }.exceptionOrNull()

            assertNotNull(failure)
            assertNull(db.syncShadowDao().get(OWNER, PROFILE, "task", "doc-1"))
        }

    @Test
    fun `a cancelled confirmation writes nothing and reports no outcome`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)
            val job = Job(coroutineContext[Job])
            val child = CoroutineScope(coroutineContext + job)
            // The cancellation happens inside the write transaction: the scope is
            // resolved there, so the transaction is already open when the job dies.
            val cancelling =
                RoomSyncStorage(
                    db,
                    leases,
                    SyncDocumentScopeResolver { _, _ ->
                        job.cancel()
                        scope
                    },
                )

            val failure =
                runCatching {
                    child.async { cancelling.confirmPulledDocument(scope, confirmation(), lease) }.await()
                }.exceptionOrNull()

            assertNotNull(failure)
            assertTrue(failure is kotlinx.coroutines.CancellationException)
            assertNull(db.syncShadowDao().get(OWNER, PROFILE, "task", "doc-1"))
        }

    @Test
    fun `cancelling before the writer commits rolls back a confirmed shadow`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            val lease = assertNotNull(leases.mint(scope))
            val wroteShadow = CompletableDeferred<Unit>()
            val writer =
                launch {
                    db.withWriteTransaction {
                        assertEquals(
                            SyncShadowConfirmationOutcome.Confirmed,
                            storage.confirmPulledDocument(scope, confirmation(), lease),
                        )
                        assertNotNull(storage.loadShadow(scope, "task", "doc-1"))
                        wroteShadow.complete(Unit)
                        awaitCancellation()
                    }
                }

            wroteShadow.await()
            writer.cancelAndJoin()

            assertNull(storage.loadShadow(scope, "task", "doc-1"))
        }

    @Test
    fun `a confirmation that is replayed after a failure completes safely`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            db.useWriterConnection { connection ->
                connection.executeSQL(
                    "CREATE TRIGGER boom BEFORE INSERT ON sync_shadow BEGIN SELECT RAISE(ABORT, 'boom'); END;",
                )
            }
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)
            runCatching { storage.confirmPulledDocument(scope, confirmation(), lease) }
            db.useWriterConnection { connection ->
                connection.executeSQL("DROP TRIGGER boom")
            }

            val outcome = storage.confirmPulledDocument(scope, confirmation(), lease)

            assertEquals(SyncShadowConfirmationOutcome.Confirmed, outcome)
            val record = storage.loadShadow(scope, "task", "doc-1")
            assertEquals(3L, record?.confirmedVersion)
            assertEquals(mapOf("title" to SyncValue.Text("from the server")), record?.confirmedFields)
        }

    @Test
    fun `a document of another profile of the same owner is refused`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            db.profileDao().upsert(profileRow(OTHER_PROFILE))
            val scoped = storageWithScope(engineScope(profileId = OTHER_PROFILE))
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)

            val outcome = scoped.confirmPulledDocument(scope, confirmation(), lease)

            assertEquals(SyncShadowConfirmationOutcome.ScopeGone, outcome)
            assertNull(db.syncShadowDao().get(OWNER, OTHER_PROFILE, "task", "doc-1"))
        }

    @Test
    fun `a document of another profile recreated after the lease is refused`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            db.profileDao().upsert(profileRow(OTHER_PROFILE))
            val scoped = storageWithScope(engineScope(profileId = OTHER_PROFILE))
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)
            // The other profile is deleted and created anew: its id is the same, its
            // incarnation is not, and the lease of this cycle says nothing about it.
            db.profileDao().deleteById(OTHER_PROFILE)
            db.profileDao().upsert(profileRow(OTHER_PROFILE))

            val outcome = scoped.confirmPulledDocument(scope, confirmation(), lease)

            assertEquals(SyncShadowConfirmationOutcome.ScopeGone, outcome)
            assertNull(db.syncShadowDao().get(OWNER, OTHER_PROFILE, "task", "doc-1"))
        }

    @Test
    fun `an account-scoped document is confirmed in the account scope of the cycle's owner`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scoped = storageWithScope(accountScope())
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)

            val outcome = scoped.confirmPulledDocument(scope, confirmation(), lease)

            assertEquals(SyncShadowConfirmationOutcome.Confirmed, outcome)
            assertNotNull(db.syncShadowDao().get(OWNER, "", "task", "doc-1"))
            assertNull(db.syncShadowDao().get(OWNER, PROFILE, "task", "doc-1"))
        }

    @Test
    fun `a document of the cycle's own scope is confirmed`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)

            val outcome = storage.confirmPulledDocument(scope, confirmation(), lease)

            assertEquals(SyncShadowConfirmationOutcome.Confirmed, outcome)
            assertNotNull(db.syncShadowDao().get(OWNER, PROFILE, "task", "doc-1"))
        }

    /** A storage whose resolver answers with [target] for every document type. */
    private fun storageWithScope(target: SyncScope): RoomSyncStorage =
        RoomSyncStorage(db, leases, SyncDocumentScopeResolver { _, _ -> target })

    private fun confirmation(
        version: Long = 3,
        title: String = "from the server",
    ): SyncShadowConfirmation =
        SyncShadowConfirmation(
            documentType = "task",
            documentId = "doc-1",
            confirmedVersion = version,
            confirmedFields = mapOf("title" to SyncValue.Text(title)),
        )
}
