package com.singularity.todo.core.database

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import com.singularity.todo.core.error.runCatchingCancellable
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A populated database, carried from the oldest supported schema to the head.
 *
 * ## What the round-trip test does not say
 *
 * [MigrationRoundTripTest] opens every exported version and checks that the
 * schema it lands on is the schema the code declares. It carries one row, in
 * `tasks`, and checks that the row is still there. That is a *schema* claim:
 * a migration that empties a table the user had rows in, or rewrites a link,
 * would pass it.
 *
 * This test is the *data* claim: a database that holds the rows a user would
 * really have — tasks, notes, projects, tags, the links between them, the
 * reminders, the attachments, the queued patches — is carried through the
 * whole chain, and what comes out is compared with what went in. The links are
 * part of it: a note that pointed at a task still points at it, and the
 * foreign keys hold.
 *
 * ## The two fixtures, and why there are two
 *
 * The oldest supported schema is [OLDEST_SUPPORTED] — the first version the
 * chain can carry to the head. It predates half the tables (there are no task
 * dependencies, and no profiles), so the fixture at that version holds what
 * that version had.
 *
 * The second fixture is at [RELATIONSHIP_VERSION], a version that has the
 * rest: the dependencies, the profiles, the attachment metadata, and the note
 * that points at a task. It crosses the step that rebuilds the `tasks` table
 * ([Migration45To46]), which is where a link to a task can be lost — the
 * table is dropped and recreated, and the note that points at a task loses
 * that point when the foreign key fires.
 *
 * ## What is asserted, and what is not
 *
 * The assertions are about data and about the invariants a user's database has
 * to keep: the rows, the links, the foreign keys, the unique indices, the
 * full-text index. A migration that produced the right schema and lost the
 * data fails here.
 *
 * One loss is asserted rather than prevented: [Migration37To38] empties the
 * two queue tables, because a queued patch cannot be attributed to an account.
 * That is a decision, and this test says so out loud — the queue is empty
 * after the upgrade, and everything else is not.
 */
@Tag("slow")
@Tag("slow:migration")
class PopulatedUpgradeTest {
    /**
     * The oldest schema the chain can carry to the head — the app's own
     * declaration, not a number written here.
     *
     * The chain's first step is 5 → 6, so a version 5 database is the oldest
     * one with a path to the head; the exports below it (4) have none, and a
     * database that old is refused rather than carried.
     */
    private companion object {
        const val OLDEST_SUPPORTED = OLDEST_SUPPORTED_SCHEMA_VERSION

        /** The version whose fixture has the dependencies, the profiles and the links. */
        const val RELATIONSHIP_VERSION = 45
    }

    private val fixture = DatabaseTestFixture.onDisk()

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `the oldest supported schema reaches the head with the data it held`() =
        runTest {
            fixture.connect().use { connection ->
                applyExportedSchema(OLDEST_SUPPORTED, connection)
                plantOldest(connection)
            }

            val database = openHead()

            assertTheRowsSurvived()
            assertTheLinksSurvived()
            assertTheIndexesAreThere()
            assertTheQueueIsEmpty()
        }

    /** The rows the fixture planted, read back from the upgraded database. */
    private suspend fun assertTheRowsSurvived() {
        assertEquals(
            headIdentityHash(),
            text("SELECT identity_hash FROM room_master_table WHERE id = 42"),
            "the upgraded database must carry the identity hash of the head schema — " +
                "Room accepts the schema only if the chain produced exactly it",
        )
        assertEquals("Pay the rent", text("SELECT title FROM tasks WHERE id = 't1'"), "the task title")
        assertEquals("High", text("SELECT priority FROM tasks WHERE id = 't1'"), "the task priority")
        assertEquals("Task", text("SELECT kind FROM tasks WHERE id = 't1'"), "the task kind")
        assertEquals("p1", text("SELECT project_id FROM tasks WHERE id = 't1'"), "the task's project")
        assertEquals("1000", text("SELECT created_at FROM tasks WHERE id = 't1'"), "the task's timestamp")
        assertEquals("u1", text("SELECT user_id FROM tasks WHERE id = 't1'"), "the task's owner")
        assertEquals("LOCAL_ONLY", text("SELECT sync_status FROM tasks WHERE id = 't1'"), "the task's sync status")
        assertEquals("Home", text("SELECT name FROM projects WHERE id = 'p1'"), "the project name")
        assertEquals("Rent note", text("SELECT title FROM notes WHERE id = 'n1'"), "the note title")
        assertEquals("Errands", text("SELECT name FROM tags WHERE id = 'g1'"), "the tag name")
        assertEquals(
            "errands",
            text("SELECT name_normalized FROM tags WHERE id = 'g1'"),
            "the tag's normalized name — the column the uniqueness is built on",
        )
    }

    /** The links between the rows: the rows are there, but are they still connected? */
    private suspend fun assertTheLinksSurvived() {
        assertEquals(
            "c1|t1",
            text("SELECT id || '|' || task_id FROM checklist_items WHERE id = 'c1'"),
            "the checklist row and the task it belongs to",
        )
        assertEquals(
            "r1|t1|30",
            text("SELECT id || '|' || task_id || '|' || offset_minutes FROM task_reminders WHERE id = 'r1'"),
            "the reminder, its task and its offset",
        )
        assertEquals(
            "a1|t1|abc|image/png",
            text(
                "SELECT id || '|' || task_id || '|' || checksum || '|' || mime_type FROM attachments WHERE id = 'a1'",
            ),
            "the attachment, its task and its metadata",
        )
        assertEquals(
            "2",
            text("SELECT COUNT(*) FROM task_tags"),
            "both tag links — the join table is what a tag on a task is",
        )
        assertEquals(
            "g2",
            text("SELECT tag_id FROM task_tags WHERE task_id = 't1'"),
            "the tag the task carries",
        )
    }

    /** The indices the chain builds, and the one the chain is allowed to lose. */
    private suspend fun assertTheIndexesAreThere() {
        assertEquals(
            "1",
            text("SELECT COUNT(*) FROM tasks_fts WHERE tasks_fts MATCH 'rent'"),
            "the full-text index must find the task the upgrade carried — the step that " +
                "builds the index fills it from the rows that are on disk",
        )
        assertEquals(
            "1",
            text(
                "SELECT COUNT(*) FROM pragma_index_list('tags') " +
                    "WHERE name = 'index_tags_user_id_name_normalized' AND \"unique\" = 1",
            ),
            "the unique index on the normalized tag name must be there after the upgrade — " +
                "the step that creates it is a manual migration, so nothing else would " +
                "bring it back",
        )
        val duplicate = runCatchingCancellable { insertDuplicateLiveTag() }.exceptionOrNull()
        assertTrue(
            duplicate != null && duplicate.message.orEmpty().contains("UNIQUE", ignoreCase = true),
            "a second live tag with the same normalized name must be refused by the unique " +
                "index, was: $duplicate",
        )
    }

    /** The one loss the chain declares: the queue, emptied by the step that gives it an owner. */
    private suspend fun assertTheQueueIsEmpty() {
        assertEquals(
            "0",
            text("SELECT COUNT(*) FROM sync_outbox"),
            "the queue is empty after the upgrade: a patch that predates the owner column " +
                "cannot be attributed to an account, and the migration drops it rather than " +
                "file it under the wrong one — see Migration37To38",
        )
    }

    @Test
    fun `the links between the rows survive the chain`() =
        runTest {
            fixture.connect().use { connection ->
                applyExportedSchema(RELATIONSHIP_VERSION, connection)
                plantRelationships(connection)
            }

            val database = openHead()

            assertEquals(
                "t1",
                text("SELECT task_id FROM notes WHERE id = 'n1'"),
                "the note still points at its task — the step that rebuilds the `tasks` table " +
                    "must not take the note's point with it",
            )
            assertEquals(
                "t1|t2|BLOCKS",
                text("SELECT task_id || '|' || depends_on_task_id || '|' || verb FROM task_dependencies"),
                "the dependency and the verb it was written with",
            )
            assertEquals("Work", text("SELECT name FROM profiles WHERE id = 'pr1'"), "the profile")
            assertEquals(
                "u1|pr1|42",
                text("SELECT owner_id || '|' || profile_id || '|' || last_lsn FROM sync_state"),
                "the sync bookkeeping — which owner, which profile, how far it got",
            )
            assertEquals(
                "an1|a1|u1|0|10",
                text(
                    "SELECT id || '|' || attachment_id || '|' || user_id || '|' || range_start || '|' || range_end " +
                        "FROM attachment_annotations WHERE id = 'an1'",
                ),
                "the annotation and the attachment it marks",
            )
            assertEquals(
                "0",
                text("SELECT COUNT(*) FROM pragma_foreign_key_check"),
                "no foreign key may be broken after the upgrade",
            )
        }

    @Test
    fun `the database the chain cannot carry is refused, not wiped`() =
        runTest {
            fixture.connect().use { connection ->
                applyExportedSchema(OLDEST_SUPPORTED - 1, connection)
                connection.execSQL(
                    "INSERT INTO tasks (id, title, priority, kind, someday, is_pinned, created_at, updated_at, " +
                        "user_id, server_version, sync_status) " +
                        "VALUES ('t1', 'Pay the rent', 'High', 'Task', 0, 0, 1000, 1000, 'u1', 0, 'LOCAL_ONLY')",
                )
            }

            assertFailsWith<IllegalStateException> {
                openHead()
            }

            assertEquals(
                "Pay the rent",
                rawText("SELECT title FROM tasks WHERE id = 't1'"),
                "a database the chain cannot carry must still hold its rows — a refusal is not a wipe",
            )
        }

    /**
     * Opens the database through Room, which runs the whole chain.
     *
     * Building the database object does not open the file: Room opens on the
     * first query, and the query is what runs the chain.
     */
    private suspend fun openHead(): AppDatabase {
        val database = fixture.database()
        database.taskDao().getById("__upgrade_probe__")
        return database
    }

    /**
     * The first column of the one row the query returns, as text.
     *
     * Exactly one row, or the query has failed: a query that returns no row
     * has lost the row the fixture planted, and reading it as a value would
     * let the loss pass as the expectation; a query that returns more than
     * one has no single first column to speak of. A SQL NULL reads as the
     * text `null`, which is what SQLite itself prints for it.
     */
    private suspend fun text(sql: String): String {
        val database = fixture.database()
        return database.useConnection(isReadOnly = true) { transactor ->
            transactor.usePrepared(sql) { statement ->
                singleText(statement, sql, "the upgraded database")
            }
        }
    }

    /**
     * Inserts a second live tag carrying the normalized name of the planted one.
     *
     * The point is the refusal: an index is only observable by running a
     * statement against it, so the unique index is checked by the statement it
     * is there to refuse.
     */
    private suspend fun insertDuplicateLiveTag() {
        val database = fixture.database()
        database.useConnection(isReadOnly = false) { transactor ->
            transactor.usePrepared(
                "INSERT INTO tags (id, user_id, name, name_normalized, color, created_at, updated_at, " +
                    "sort_order, server_version, sync_status) " +
                    "VALUES ('g9', 'u1', 'ERRANDS', 'errands', 1, 2000, 2000, 0, 0, 'LOCAL_ONLY')",
            ) { statement ->
                statement.step()
            }
        }
    }

    /**
     * The first column of the one row the query returns, read from the file
     * itself rather than through Room.
     *
     * A file Room refused to open is still a file with rows in it, and the
     * question the refusal has to answer is whether those rows are still
     * there. Room cannot be asked: it is the thing that refused.
     *
     * The row count is as strict as everywhere else: a refusal that emptied
     * the table would fail here rather than read as an empty string.
     */
    private suspend fun rawText(sql: String): String {
        val connection = fixture.connect()
        return connection.use {
            val statement = it.prepare(sql)
            try {
                singleText(statement, sql, "the refused database")
            } finally {
                statement.close()
            }
        }
    }

    /** The identity hash of the head schema, as the export states it. */
    private fun headIdentityHash(): String {
        val export = Json.parseToJsonElement(schemaFile(SCHEMA_VERSION).readText()).jsonObject
        val hash =
            export["database"]
                ?.jsonObject
                ?.get("identityHash")
                ?.jsonPrimitive
                ?.content
        return requireNotNull(hash) {
            "the head schema export must carry the identity hash of the schema"
        }
    }

    /**
     * The rows a user of the oldest supported schema would have had.
     *
     * Every table that version has, with the values a real row holds: the
     * enums in their stored form (`High`, `Task`, `LOCAL_ONLY`), the owner, the
     * timestamps, and the links — a task in a project, a task with a tag, a
     * checklist row, a reminder and an attachment that belong to it.
     *
     * The rows themselves are not written here: they live in one file that the
     * Android tier reads too, so both tiers carry the same database and a
     * change to the fixture cannot land on one tier only.
     */
    private fun plantOldest(connection: SQLiteConnection) {
        for (statement in PopulatedFixture.statements()) {
            connection.execSQL(statement)
        }
    }

    /**
     * The rows a user of [RELATIONSHIP_VERSION] would have had.
     *
     * The tables that version has and the oldest one does not: the
     * dependencies, the profiles, the attachment metadata, the sync state —
     * and the note that points at a task, which is the link the step that
     * rebuilds the `tasks` table can lose.
     *
     * The rows themselves are not written here: they live in one file that
     * the Android tier reads too, so both tiers plant the same database and a
     * change to the fixture cannot land on one tier only.
     */
    private fun plantRelationships(connection: SQLiteConnection) {
        for (statement in PopulatedFixture.statements(PopulatedFixture.RELATIONSHIP_FILE_NAME)) {
            connection.execSQL(statement)
        }
    }
}
