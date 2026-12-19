package com.singularity.todo.core.database

import androidx.sqlite.execSQL
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The v59 to v60 upgrade (Migration59To60) and what it does to a shelved patch.
 *
 * v60 adds `sync_dead_letter.profile_id`. The DDL is validated by Room against the
 * exported schema when the database is opened, so what is worth testing is the decision
 * the column encodes: an existing shelved patch comes out of the upgrade
 * **unassigned**, not filed under a guessed profile.
 *
 * ## Why the row survives at all
 *
 * The earlier owner migration (Migration37To38) cleared the table, because the rows
 * it could not attribute had to go rather than be attributed wrongly. This one does
 * not clear: a shelved patch is the user's own work, and clearing it would destroy
 * work the user could otherwise put back on the outbox. The cost of carrying the rows
 * forward is that their profile is unknown - a smaller loss than losing the row.
 */
@Tag("slow")
@Tag("slow:migration")
class Migration59To60Test {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()

    /** A v59 database with one shelved patch in it, opened through Room. */
    private fun openMigrated(): AppDatabase {
        fixture.connect().use { connection ->
            applyExportedSchema(59, connection)
            connection.execSQL(
                "INSERT INTO sync_dead_letter " +
                    "(patch_id, owner_id, entity_id, entity_type, payload, " +
                    "created_at, failed_at, attempts, last_error) " +
                    "VALUES ('patch-1','owner-1','entity-1','task','a-patch-payload'," +
                    "1,2,10,'the server refused it')",
            )
        }
        return fixture.database()
    }

    @Test
    fun `a shelved patch survives the upgrade`() =
        runTest {
            val db = openMigrated()
            try {
                val row = assertNotNull(db.syncDeadLetterDao().getAll().firstOrNull())

                assertEquals("patch-1", row.patchId, "the upgrade dropped the user's own work")
                assertEquals("owner-1", row.ownerId, "and its owner")
                assertEquals(10, row.attempts, "and how many times it had been tried")
            } finally {
                db.close()
            }
        }

    /**
     * The load-bearing assertion: the row's profile is not guessed at.
     *
     * A backfill would have to pick a profile, and a wrong pick files one profile's
     * work under another - silently, to work the user cannot see. The empty string
     * says "not known", which is the truth.
     */
    @Test
    fun `a shelved patch comes out of the upgrade without a profile, not with a guessed one`() =
        runTest {
            val db = openMigrated()
            try {
                val row = assertNotNull(db.syncDeadLetterDao().getAll().firstOrNull())

                assertEquals(
                    "",
                    row.profileId,
                    "the upgrade attributed an existing patch to a profile instead of leaving it unassigned",
                )
            } finally {
                db.close()
            }
        }
}
