package com.singularity.todo.core.sync.engine

import androidx.room3.withWriteTransaction
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.ObservingDriver
import com.singularity.todo.core.database.WriteTransactionProbe
import com.singularity.todo.core.sync.SyncShadowEntity
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncInFlightMarker
import io.github.gazon1.syncengine.contract.SyncShadowConfirmation
import io.github.gazon1.syncengine.contract.SyncShadowConfirmationOutcome
import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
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
 * What a pull confirmation does to the confirmed state of a shadow.
 *
 * Every case runs against the app's own database, because the thing under test is
 * what the database commits: the version guard, the preserved in-flight marker and
 * the scope the row lands in. A fake would prove that the adapter asked the right
 * questions, not that the database answered them.
 */
@Tag("slow")
@Tag("slow:data")
class RoomSyncConfirmPulledDocumentTest {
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
    fun `the first confirmation creates the shadow of a document this device never pushed`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)

            val outcome =
                storage.confirmPulledDocument(
                    scope = scope,
                    confirmation = confirmation(version = 3, title = "from the server"),
                    lease = lease,
                )

            assertEquals(SyncShadowConfirmationOutcome.Confirmed, outcome)
            val record = storage.loadShadow(scope, "task", "doc-1")
            assertNotNull(record)
            assertEquals(3L, record.confirmedVersion)
            assertEquals(mapOf("title" to SyncValue.Text("from the server")), record.confirmedFields)
            assertNull(record.inFlightPatchId)
            assertNull(record.inFlightFields)
        }

    @Test
    fun `the same confirmation twice is idempotent`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)
            storage.confirmPulledDocument(scope, confirmation(version = 4, title = "same"), lease)

            val second = storage.confirmPulledDocument(scope, confirmation(version = 4, title = "same"), lease)

            assertEquals(SyncShadowConfirmationOutcome.Confirmed, second)
            val record = storage.loadShadow(scope, "task", "doc-1")
            assertEquals(4L, record?.confirmedVersion)
            assertEquals(mapOf("title" to SyncValue.Text("same")), record?.confirmedFields)
        }

    @Test
    fun `an older confirmation is superseded and the newer confirmed state stays`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)
            storage.confirmPulledDocument(scope, confirmation(version = 9, title = "newer"), lease)

            val outcome = storage.confirmPulledDocument(scope, confirmation(version = 4, title = "older"), lease)

            assertEquals(SyncShadowConfirmationOutcome.Superseded, outcome)
            val record = storage.loadShadow(scope, "task", "doc-1")
            assertEquals(9L, record?.confirmedVersion)
            assertEquals(mapOf("title" to SyncValue.Text("newer")), record?.confirmedFields)
        }

    @Test
    fun `a newer confirmation replaces the older confirmed state`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)
            storage.confirmPulledDocument(scope, confirmation(version = 4, title = "older"), lease)

            val outcome = storage.confirmPulledDocument(scope, confirmation(version = 9, title = "newer"), lease)

            assertEquals(SyncShadowConfirmationOutcome.Confirmed, outcome)
            val record = storage.loadShadow(scope, "task", "doc-1")
            assertEquals(9L, record?.confirmedVersion)
            assertEquals(mapOf("title" to SyncValue.Text("newer")), record?.confirmedFields)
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
    fun `a confirmation keeps the in-flight marker and the in-flight fields`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            db.syncShadowDao().upsert(
                SyncShadowEntity(
                    ownerId = OWNER,
                    profileId = PROFILE,
                    entityType = "task",
                    entityId = "doc-1",
                    confirmedJson = """{"title":"old"}""",
                    inFlightJson = """{"title":"local"}""",
                    inFlightPatchId = "patch-1",
                    serverVersion = 2,
                ),
            )
            val lease = leases.mint(scope)
            assertNotNull(lease)

            val outcome =
                storage.confirmPulledDocument(
                    scope,
                    confirmation(version = 3, title = "from the server"),
                    lease,
                )

            assertEquals(SyncShadowConfirmationOutcome.Confirmed, outcome)
            val row = db.syncShadowDao().get(OWNER, PROFILE, "task", "doc-1")
            assertNotNull(row)
            assertEquals("patch-1", row.inFlightPatchId)
            assertEquals("""{"title":"local"}""", row.inFlightJson)
            assertEquals(3L, row.serverVersion)
            assertTrue(row.confirmedJson.contains("from the server"))
        }

    @Test
    fun `a confirmation updates the row instead of writing a second one`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)
            storage.confirmPulledDocument(scope, confirmation(version = 3, title = "first"), lease)

            storage.confirmPulledDocument(scope, confirmation(version = 5, title = "second"), lease)

            val rows = db.syncShadowDao().getAll(OWNER, PROFILE, listOf("doc-1"))
            assertEquals(1, rows.size)
            assertEquals(5L, rows.single().serverVersion)
        }

    @Test
    fun `an account-scoped document is confirmed in the account scope whatever profile is active`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            val scoped =
                RoomSyncStorage(
                    db,
                    leases,
                    SyncDocumentScopeResolver { _, documentType ->
                        if (documentType == "profile") accountScope() else engineScope()
                    },
                )
            val scope = engineScope()
            val lease = leases.mint(scope)
            assertNotNull(lease)

            val outcome =
                scoped.confirmPulledDocument(
                    scope = scope,
                    confirmation =
                        SyncShadowConfirmation(
                            documentType = "profile",
                            documentId = "doc-1",
                            confirmedVersion = 3,
                            confirmedFields = mapOf("name" to SyncValue.Text("work")),
                        ),
                    lease = lease,
                )

            assertEquals(SyncShadowConfirmationOutcome.Confirmed, outcome)
            assertNotNull(db.syncShadowDao().get(OWNER, "", "profile", "doc-1"))
            assertNull(db.syncShadowDao().get(OWNER, PROFILE, "profile", "doc-1"))
        }

    @Test
    fun `the same document id in two profiles stays in two profiles`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE))
            db.profileDao().upsert(profileRow(OTHER_PROFILE))
            val first = engineScope()
            val second = engineScope(profileId = OTHER_PROFILE)
            val firstLease = leases.mint(first)
            val secondLease = leases.mint(second)
            assertNotNull(firstLease)
            assertNotNull(secondLease)

            storage.confirmPulledDocument(first, confirmation(version = 3, title = "first"), firstLease)
            storage.confirmPulledDocument(second, confirmation(version = 7, title = "second"), secondLease)

            assertEquals(3L, storage.loadShadow(first, "task", "doc-1")?.confirmedVersion)
            assertEquals(7L, storage.loadShadow(second, "task", "doc-1")?.confirmedVersion)
        }

    @Test
    fun `the same document id in two accounts stays in two accounts`() =
        runTest {
            db.profileDao().upsert(profileRow(PROFILE, userId = OWNER))
            db.profileDao().upsert(profileRow(PROFILE, userId = OTHER_OWNER))
            val mine = engineScope()
            val theirs = engineScope(ownerId = OTHER_OWNER)
            val myLease = leases.mint(mine)
            val theirLease = leases.mint(theirs)
            assertNotNull(myLease)
            assertNotNull(theirLease)

            storage.confirmPulledDocument(mine, confirmation(version = 3, title = "mine"), myLease)
            storage.confirmPulledDocument(theirs, confirmation(version = 8, title = "theirs"), theirLease)

            assertEquals(3L, storage.loadShadow(mine, "task", "doc-1")?.confirmedVersion)
            assertEquals(8L, storage.loadShadow(theirs, "task", "doc-1")?.confirmedVersion)
        }

    @Test
    fun `a competing confirmation keeps the version and pending mutation committed by the first writer`() =
        runTest {
            DatabaseTestFixture.onDisk().use { disk ->
                val firstDatabase = disk.database()
                firstDatabase.profileDao().upsert(profileRow(PROFILE))
                val firstLeases = SyncScopeLeaseIssuer(firstDatabase.syncStateDao())
                val scope = engineScope()
                val lease = assertNotNull(firstLeases.mint(scope))
                val firstStorage = RoomSyncStorage(firstDatabase, firstLeases)
                val probe = WriteTransactionProbe()
                val otherDatabase = disk.anotherInstance(driver = ObservingDriver(disk.driver(), probe))
                assertNotNull(otherDatabase.profileDao().getById(PROFILE))
                probe.arm()
                val otherStorage = RoomSyncStorage(otherDatabase, SyncScopeLeaseIssuer(otherDatabase.syncStateDao()))
                val pendingFields = mapOf("title" to SyncValue.Text("uncommitted local edit"))

                val delayed =
                    firstDatabase.withWriteTransaction {
                        firstStorage.enqueueWithShadow(
                            engineOutbox(scope, enginePatch("new-marker")),
                            engineShadow(scope, inFlightPatchId = "new-marker", inFlightFields = pendingFields),
                        )
                        assertEquals(
                            SyncShadowConfirmationOutcome.Confirmed,
                            firstStorage.confirmPulledDocument(
                                scope,
                                confirmation(version = 9, title = "newer"),
                                lease,
                            ),
                        )
                        async(start = CoroutineStart.UNDISPATCHED) {
                            otherStorage.confirmPulledDocument(
                                scope,
                                confirmation(version = 3, title = "older"),
                                lease,
                            )
                        }.also {
                            probe.await()
                            assertTrue(probe.awaitNativeStep(2.seconds, 10.milliseconds), probe.contentionDiagnostic())
                        }
                    }

                assertEquals(SyncShadowConfirmationOutcome.Superseded, delayed.await())
                val confirmed = assertNotNull(otherStorage.loadShadow(scope, "task", "doc-1"))
                assertEquals(9L, confirmed.confirmedVersion)
                assertEquals(mapOf("title" to SyncValue.Text("newer")), confirmed.confirmedFields)
                assertEquals("new-marker", confirmed.inFlightPatchId)
                assertEquals(pendingFields, confirmed.inFlightFields)
            }
        }

    private fun confirmation(
        version: Long,
        title: String,
        documentType: String = "task",
        documentId: String = "doc-1",
    ): SyncShadowConfirmation =
        SyncShadowConfirmation(
            documentType = documentType,
            documentId = documentId,
            confirmedVersion = version,
            confirmedFields = mapOf("title" to SyncValue.Text(title)),
        )
}
