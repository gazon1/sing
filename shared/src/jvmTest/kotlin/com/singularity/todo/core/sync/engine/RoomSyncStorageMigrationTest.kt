package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.SCHEMA_VERSION
import com.singularity.todo.core.database.applyExportedSchema
import io.github.gazon1.syncengine.contract.SyncShadowConfirmation
import io.github.gazon1.syncengine.contract.SyncShadowConfirmationOutcome
import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The adapter on a database that was not created by it.
 *
 * The adapter is a pure consumer of the existing tables: it adds no table, no
 * column and no migration, so a database that was written by the previous
 * version has to open, migrate and serve the adapter exactly as it always did.
 * The schema that is planted here is Room's own export of the version before the
 * head, and Room runs the real chain over it when the file is opened.
 */
@Tag("slow")
@Tag("slow:migration")
class RoomSyncStorageMigrationTest {
    @Test
    fun `an existing database opens with the same schema and serves the adapter`() =
        runTest {
            DatabaseTestFixture.onDisk().use { fixture ->
                fixture.connect().use { connection ->
                    applyExportedSchema(SCHEMA_VERSION - 1, connection)
                }
                val db = fixture.database()
                db.profileDao().upsert(profileRow(PROFILE))
                val leases = SyncScopeLeaseIssuer(db.syncStateDao())
                val storage = RoomSyncStorage(db, leases)
                val scope = engineScope()
                val lease = leases.mint(scope)
                assertEquals(
                    SyncShadowConfirmationOutcome.Confirmed,
                    storage.confirmPulledDocument(
                        scope = scope,
                        confirmation =
                            SyncShadowConfirmation(
                                documentType = "task",
                                documentId = "doc-1",
                                confirmedVersion = 3,
                                confirmedFields = mapOf("title" to SyncValue.Text("from the server")),
                            ),
                        lease = lease!!,
                    ),
                )
            }
        }
}
