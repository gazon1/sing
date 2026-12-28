package com.singularity.todo.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room3.executeSQL
import androidx.room3.useWriterConnection
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.MediumTest
import com.singularity.todo.core.database.contract.createSqlDriver
import com.singularity.todo.core.sync.engine.RoomSyncCursorStore
import com.singularity.todo.core.sync.engine.RoomSyncStorage
import com.singularity.todo.core.sync.engine.SyncDocumentScopeResolver
import com.singularity.todo.core.sync.engine.SyncScopeLeaseIssuer
import com.singularity.todo.testing.InstrumentedTestBase
import io.github.gazon1.syncengine.contract.HlcTimestamp
import io.github.gazon1.syncengine.contract.PatchOperation
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncOutboxRecord
import io.github.gazon1.syncengine.contract.SyncPatch
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncShadowConfirmation
import io.github.gazon1.syncengine.contract.SyncShadowConfirmationOutcome
import io.github.gazon1.syncengine.contract.SyncShadowRecord
import io.github.gazon1.syncengine.contract.SyncValue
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

    private suspend fun withDatabase(block: suspend (AppDatabase) -> Unit) {
        val context: Context = ApplicationProvider.getApplicationContext()
        val file = File.createTempFile("room-sync-", ".db", context.cacheDir)
        try {
            val db = AppDatabaseFactory.build(createSqlDriver(), file.absolutePath)
            try {
                db.profileDao().upsert(profile())
                block(db)
            } finally {
                db.close()
            }
        } finally {
            SQLiteDatabase.deleteDatabase(file)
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
    ): SyncShadowRecord = SyncShadowRecord(scope, "profile", DOCUMENT, version, emptyMap(), PATCH, pendingFields)

    private fun outbox(scope: SyncScope): SyncOutboxRecord =
        SyncOutboxRecord(
            scope = scope,
            patch =
                SyncPatch(
                    patchId = PATCH,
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
