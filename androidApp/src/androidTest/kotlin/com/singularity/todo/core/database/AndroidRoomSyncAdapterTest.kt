package com.singularity.todo.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room3.executeSQL
import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.MediumTest
import com.singularity.todo.core.database.contract.createSqlDriver
import com.singularity.todo.core.sync.engine.RoomSyncCursorStore
import com.singularity.todo.core.sync.engine.RoomSyncStorage
import com.singularity.todo.core.sync.engine.SyncDocumentScopeResolver
import com.singularity.todo.core.sync.engine.SyncScopeLeaseIssuer
import com.singularity.todo.testing.InstrumentedTestBase
import io.github.gazon1.syncengine.contract.DeadLetterKind
import io.github.gazon1.syncengine.contract.HlcTimestamp
import io.github.gazon1.syncengine.contract.PatchOperation
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncDeadLetterRecord
import io.github.gazon1.syncengine.contract.SyncInFlightMarker
import io.github.gazon1.syncengine.contract.SyncOutboxRecord
import io.github.gazon1.syncengine.contract.SyncPatch
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncShadowConfirmation
import io.github.gazon1.syncengine.contract.SyncShadowConfirmationOutcome
import io.github.gazon1.syncengine.contract.SyncShadowRecord
import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Exercises the published storage and cursor contracts through the shipping Android SQLite driver. */
@RunWith(AndroidJUnit4::class)
@MediumTest
@Suppress("NoRunBlocking") // AndroidJUnit4 runs synchronous test methods.
class AndroidRoomSyncAdapterTest : InstrumentedTestBase() {
    private val profileScope = SyncScope("sync-test-owner", "sync-test-profile")
    private val accountScope = profileScope.copy(profileId = "")
    private val pendingFields = mapOf("name" to SyncValue.Text("local edit"))

    @Test
    fun aPullConfirmationPreservesPendingFieldsAndOwnsItsAccountScope() =
        runBlocking {
            withDatabase { db ->
                val leases = SyncScopeLeaseIssuer(db.syncStateDao())
                val lease = checkNotNull(leases.mint(profileScope))
                val storage = RoomSyncStorage(db, leases, SyncDocumentScopeResolver { _, _ -> accountScope })
                val inbound = confirmation(5)

                assertEquals(
                    SyncShadowConfirmationOutcome.Confirmed,
                    storage.confirmPulledDocument(profileScope, inbound, lease),
                )
                assertEquals(5L, storage.loadShadow(accountScope, "profile", DOCUMENT)?.confirmedVersion)
                assertNull(storage.loadShadow(profileScope, "profile", DOCUMENT))

                storage.enqueueWithShadow(outbox(accountScope), shadow(accountScope, version = 5))
                val later = confirmation(9)
                assertEquals(
                    SyncShadowConfirmationOutcome.Confirmed,
                    storage.confirmPulledDocument(profileScope, later, lease),
                )
                assertEquals(
                    SyncShadowConfirmationOutcome.Superseded,
                    storage.confirmPulledDocument(profileScope, inbound, lease),
                )
                val stored = checkNotNull(storage.loadShadow(accountScope, "profile", DOCUMENT))
                assertEquals(9L, stored.confirmedVersion)
                assertEquals(later.confirmedFields, stored.confirmedFields)
                assertEquals(PATCH, stored.inFlightPatchId)
                assertEquals(pendingFields, stored.inFlightFields)
            }
        }

    @Test
    fun aCancelledConfirmationCanBeReplayedAfterReopeningTheDatabase() =
        runBlocking {
            withDatabaseFile { file ->
                val inbound = confirmation(5)
                withOpenDatabase(file) { db ->
                    db.profileDao().upsert(profile())
                    val leases = SyncScopeLeaseIssuer(db.syncStateDao())
                    val cursors = RoomSyncCursorStore(db, leases)
                    val checkpoint = checkNotNull(cursors.capture(profileScope))
                    val storage = RoomSyncStorage(db, leases, SyncDocumentScopeResolver { _, _ -> accountScope })
                    val wroteShadow = CompletableDeferred<Unit>()
                    val writer =
                        launch {
                            db.withWriteTransaction {
                                assertEquals(
                                    SyncShadowConfirmationOutcome.Confirmed,
                                    storage.confirmPulledDocument(profileScope, inbound, checkpoint.lease),
                                )
                                assertEquals(
                                    5L,
                                    storage.loadShadow(accountScope, "profile", DOCUMENT)?.confirmedVersion,
                                )
                                wroteShadow.complete(Unit)
                                awaitCancellation()
                            }
                        }

                    wroteShadow.await()
                    writer.cancelAndJoin()
                }

                withOpenDatabase(file) { db ->
                    val leases = SyncScopeLeaseIssuer(db.syncStateDao())
                    val cursors = RoomSyncCursorStore(db, leases)
                    val checkpoint = checkNotNull(cursors.capture(profileScope))
                    val storage = RoomSyncStorage(db, leases, SyncDocumentScopeResolver { _, _ -> accountScope })
                    assertNull(storage.loadShadow(accountScope, "profile", DOCUMENT))
                    assertNull(checkpoint.cursor)

                    repeat(2) {
                        assertEquals(
                            SyncShadowConfirmationOutcome.Confirmed,
                            storage.confirmPulledDocument(profileScope, inbound, checkpoint.lease),
                        )
                    }
                    val confirmed = checkNotNull(storage.loadShadow(accountScope, "profile", DOCUMENT))
                    assertEquals(5L, confirmed.confirmedVersion)
                    assertEquals(inbound.confirmedFields, confirmed.confirmedFields)
                    assertNull(cursors.capture(profileScope)?.cursor)
                    cursors.commit(checkpoint, SyncCursor("1"))
                    assertEquals(SyncCursor("1"), cursors.capture(profileScope)?.cursor)
                }
            }
        }

    @Test
    fun aProfileThatWasRecreatedCannotBeWrittenWithTheOldLease() =
        runBlocking {
            withDatabase { db ->
                val leases = SyncScopeLeaseIssuer(db.syncStateDao())
                val storage = RoomSyncStorage(db, leases)
                val cursors = RoomSyncCursorStore(db, leases)
                val checkpoint = checkNotNull(cursors.capture(profileScope))

                db.profileDao().deleteById(profileScope.profileId)
                db.profileDao().upsert(profile())

                val confirmation = storage.confirmPulledDocument(profileScope, confirmation(5), checkpoint.lease)
                cursors.commit(checkpoint, SyncCursor("20"))

                assertEquals(SyncShadowConfirmationOutcome.ScopeGone, confirmation)
                assertNull(storage.loadShadow(profileScope, "profile", DOCUMENT))
                assertNull(cursors.capture(profileScope)?.cursor)
            }
        }

    @Test
    fun aProfileLeaseCannotConfirmInANewOwnerIncarnation() =
        runBlocking {
            withDatabase { db ->
                val leases = SyncScopeLeaseIssuer(db.syncStateDao())
                val storage = RoomSyncStorage(db, leases, SyncDocumentScopeResolver { _, _ -> accountScope })
                val stale = checkNotNull(leases.mint(profileScope))
                db.syncStateDao().rotateOwnerIncarnation(profileScope.ownerId)
                val fresh = checkNotNull(leases.mint(profileScope))
                assertEquals(
                    SyncShadowConfirmationOutcome.Confirmed,
                    storage.confirmPulledDocument(profileScope, confirmation(4), fresh),
                )

                val result = storage.confirmPulledDocument(profileScope, confirmation(9), stale)

                assertEquals(SyncShadowConfirmationOutcome.ScopeGone, result)
                assertEquals(4L, storage.loadShadow(accountScope, "profile", DOCUMENT)?.confirmedVersion)
                assertNull(storage.loadShadow(profileScope, "profile", DOCUMENT))
            }
        }

    @Test
    fun aFailedMarkerWriteRollsBackTheEnqueuedPatch() =
        runBlocking {
            withDatabase { db ->
                val storage = RoomSyncStorage(db, SyncScopeLeaseIssuer(db.syncStateDao()))
                db.useWriterConnection { connection ->
                    connection.executeSQL(
                        "CREATE TRIGGER bad_marker BEFORE INSERT ON sync_shadow " +
                            "BEGIN SELECT RAISE(ABORT, 'marker fault'); END",
                    )
                }

                val failure =
                    runCatching {
                        storage.enqueueWithShadow(outbox(accountScope), shadow(accountScope))
                    }.exceptionOrNull()

                assertTrue(failure.toString().contains("marker fault"))
                assertNull(db.syncOutboxDao().getByPatchId(PATCH))
                assertNull(storage.loadShadow(accountScope, "profile", DOCUMENT))
            }
        }

    @Test
    fun profileCycleSettlesOnlyItsClaimedRowsAndShelvesInTheirOriginalScope() =
        runBlocking {
            withDatabase { db ->
                val leases = SyncScopeLeaseIssuer(db.syncStateDao())
                val storage = RoomSyncStorage(db, leases)
                val foreignScope = accountScope.copy(ownerId = "another-owner")
                val foreignPatch = "foreign-patch"
                val replacementPatch = "replacement-patch"
                storage.enqueueWithShadow(outbox(accountScope), shadow(accountScope))
                storage.enqueueWithShadow(
                    outbox(foreignScope, foreignPatch),
                    shadow(foreignScope, patchId = foreignPatch),
                )
                val lease = checkNotNull(leases.mint(profileScope))
                val claimed = storage.claimOutbox(profileScope, 10, 1000L, true, lease).single()
                assertEquals(accountScope, claimed.scope)
                assertEquals(PATCH, claimed.patch.patchId)
                val rejected =
                    SyncDeadLetterRecord(
                        accountScope,
                        PATCH,
                        DeadLetterKind.TERMINAL_OUTBOUND_REJECTION,
                        "field_not_writable",
                        1000L,
                        "profile",
                        DOCUMENT,
                        1,
                    )
                assertTrue(storage.shelve(profileScope, rejected, lease))
                val shelved = checkNotNull(db.syncDeadLetterDao().getByPatchId(PATCH))
                assertEquals(accountScope.ownerId, shelved.ownerId)
                assertEquals(accountScope.profileId, shelved.profileId)
                assertNull(db.syncOutboxDao().getByPatchId(PATCH))

                val profilePatch = "profile-patch"
                storage.enqueueWithShadow(
                    outbox(profileScope, profilePatch),
                    shadow(profileScope, patchId = profilePatch),
                )
                assertEquals(
                    profilePatch,
                    storage
                        .claimOutbox(profileScope, 10, 1000L, true, lease)
                        .single()
                        .patch.patchId,
                )
                val replacementFields = mapOf("name" to SyncValue.Text("later local edit"))
                storage.enqueueWithShadow(
                    outbox(profileScope, replacementPatch),
                    shadow(profileScope, patchId = replacementPatch).copy(inFlightFields = replacementFields),
                )
                storage.settlePushOutcomes(
                    profileScope,
                    listOf(PushOutcome.Accepted(profilePatch, serverVersion = 7L)),
                    mapOf(profilePatch to SyncInFlightMarker(profilePatch)),
                    mapOf(profilePatch to profileScope),
                    lease,
                )

                val shadow = checkNotNull(storage.loadShadow(profileScope, "profile", DOCUMENT))
                assertEquals(replacementPatch, shadow.inFlightPatchId)
                assertEquals(replacementFields, shadow.inFlightFields)
                assertEquals(emptyMap<String, SyncValue>(), shadow.confirmedFields)
                assertEquals(replacementPatch, db.syncOutboxDao().getByPatchId(replacementPatch)?.patchId)
                assertEquals(foreignPatch, storage.loadShadow(foreignScope, "profile", DOCUMENT)?.inFlightPatchId)
                assertNull(db.syncOutboxDao().getByPatchId(foreignPatch)?.claimToken)
            }
        }

    private suspend fun withDatabase(block: suspend (AppDatabase) -> Unit) =
        withDatabaseFile { file ->
            withOpenDatabase(file) { db ->
                db.profileDao().upsert(profile())
                block(db)
            }
        }

    private suspend fun withDatabaseFile(block: suspend (File) -> Unit) {
        val context: Context = ApplicationProvider.getApplicationContext()
        val file = File.createTempFile("room-sync-", ".db", context.cacheDir)
        try {
            block(file)
        } finally {
            SQLiteDatabase.deleteDatabase(file)
        }
    }

    private suspend fun withOpenDatabase(
        file: File,
        block: suspend (AppDatabase) -> Unit,
    ) {
        val db = AppDatabaseFactory.build(createSqlDriver(), file.absolutePath)
        try {
            block(db)
        } finally {
            db.close()
        }
    }

    private fun profile(): ProfileEntity =
        ProfileEntity(
            id = profileScope.profileId,
            name = "Test profile",
            emoji = "",
            colorIdx = 0,
            isDefault = false,
            createdAt = 1L,
            updatedAt = 1L,
            userId = profileScope.ownerId,
        )

    private fun confirmation(version: Long): SyncShadowConfirmation =
        SyncShadowConfirmation("profile", DOCUMENT, version, mapOf("name" to SyncValue.Text("version $version")))

    private fun shadow(
        scope: SyncScope,
        version: Long? = null,
        patchId: String = PATCH,
    ): SyncShadowRecord = SyncShadowRecord(scope, "profile", DOCUMENT, version, emptyMap(), patchId, pendingFields)

    private fun outbox(
        scope: SyncScope,
        patchId: String = PATCH,
    ): SyncOutboxRecord =
        SyncOutboxRecord(
            scope = scope,
            patch =
                SyncPatch(
                    patchId = patchId,
                    documentType = "profile",
                    documentId = DOCUMENT,
                    baseVersion = null,
                    operations = listOf(PatchOperation.Set("name", SyncValue.Text("local edit"))),
                    timestamp = HlcTimestamp(1000, 0, "android-test"),
                ),
            createdAtEpochMillis = 1000,
            attempt = 0,
        )

    private companion object {
        const val DOCUMENT = "sync-test-document"
        const val PATCH = "sync-test-patch"
    }
}
