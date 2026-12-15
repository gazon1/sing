package com.singularity.todo.core.database

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import com.singularity.todo.core.appearance.DataStoreAppearanceSettingsRepository
import com.singularity.todo.core.settings.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import java.io.File
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The last released schema, carried to the head with the data a user would have had.
 *
 * ## What the other upgrade fixtures answer, and what this one answers
 *
 * [PopulatedUpgradeTest] carries the *oldest* schema the chain can carry, and the
 * version whose links the rebuild of the `tasks` table can lose. Both are versions
 * the app once shipped, and both are older than the version most people are
 * running.
 *
 * This fixture is the version the **last published release** wrote: v54, the schema
 * of v0.2.2. That is the version an existing installation is sitting on when the
 * user installs a newer build over it — the in-place update the runbook tells people
 * to do. A chain that carries v5 but not v54 is a chain that breaks the update
 * everybody actually performs.
 *
 * The rows live in one file, `core-database/fixtures/released-v54.sql`, which the
 * Android tier reads too: two copies of a fixture are two answers to "what did the
 * database hold", and only one of them gets updated when the answer changes.
 *
 * ## What is asserted
 *
 * The rows, the links between them, the hierarchy, the non-default values (the
 * priority, the dates, the finished task, the deferred task), the attachment row and
 * the bytes of the file that row names, and the foreign keys.
 *
 * The attachment is the one row that owns a file outside the database. The upgrade
 * does not touch it — nothing in the chain knows the file exists — and the test says
 * so: the bytes are read after the chain ran and compared with the bytes that were
 * written before it. A row that survived with a file that is gone is not a preserved
 * attachment.
 *
 * ## The second test: an incomplete database is refused, not replaced
 *
 * A database at the released schema whose `tasks` table is missing cannot be
 * migrated: the first step of the chain adds a column to that table. Room refuses
 * the file, and the refusal has to be a refusal — the rows that are still there have
 * to stay there, and no empty database may appear in their place. A user whose
 * upgrade "worked" and whose account is empty has lost everything, and the only
 * thing standing between that and a corrupt file is this assertion.
 */
@Tag("slow")
@Tag("slow:migration")
class PreviousReleaseUpgradeTest {
    private companion object {
        /** The schema the last published release wrote — v0.2.2 shipped v54. */
        const val RELEASED_SCHEMA = 54

        /** The bytes of the attachment file the row names. */
        val ATTACHMENT_BYTES = "%PDF-1.4 rent".toByteArray(Charsets.US_ASCII)
    }

    private val fixture = DatabaseTestFixture.onDisk()

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `the released schema reaches the head with the data it held`() =
        runTest {
            val attachment = File(fixture.directory(), "receipt.pdf")
            attachment.writeBytes(ATTACHMENT_BYTES)

            fixture.connect().use { connection ->
                applyExportedSchema(RELEASED_SCHEMA, connection)
                plantReleased(connection, attachment)
            }

            openHead()

            assertEquals(
                headIdentityHash(),
                text("SELECT identity_hash FROM room_master_table WHERE id = 42"),
                "the upgraded database must carry the identity hash of the head schema — " +
                    "Room accepts the schema only if the chain produced exactly it",
            )
            assertTheRowsSurvived()
            assertTheLinksSurvived()
            assertTheAttachmentFileSurvived(attachment)
        }

    /** The rows of the profile, with the values that are not the defaults. */
    private suspend fun assertTheRowsSurvived() {
        assertTheTaskRowsSurvived()
        assertTheArrangedRowsSurvived()
    }

    /** The tasks: the values a user set on them, and the column the chain added. */
    private suspend fun assertTheTaskRowsSurvived() {
        assertEquals(
            "Pay the rent|High|2026-12-20|2026-12-18|1",
            text(
                "SELECT title || '|' || priority || '|' || due_date || '|' || start_date || '|' || is_pinned FROM tasks WHERE id = 't1'",
            ),
            "the task, its priority, its dates and its pin — the values a user set",
        )
        assertEquals(
            "t1",
            text("SELECT parent_task_id FROM tasks WHERE id = 't2'"),
            "the subtask still hangs under its task — the hierarchy is a link, not a title",
        )
        assertEquals(
            "1500",
            text("SELECT completed_at FROM tasks WHERE id = 't3'"),
            "the finished task is still finished",
        )
        assertEquals(
            "1",
            text("SELECT someday FROM tasks WHERE id = 't4'"),
            "the deferred task is still deferred",
        )
        assertEquals(
            "0",
            text("SELECT sort_order FROM tasks WHERE id = 't1'"),
            "the column the chain added must have its default on the rows that were there before it",
        )
    }

    /** The rows around the tasks: the profile, and everything a user arranged. */
    private suspend fun assertTheArrangedRowsSurvived() {
        assertEquals(
            "p0",
            text("SELECT parent_id FROM projects WHERE id = 'p1'"),
            "the project still hangs under its parent project",
        )
        assertEquals(
            "Kitchen|🍳|The room we rebuilt",
            text("SELECT name || '|' || icon || '|' || description FROM projects WHERE id = 'p1'"),
            "the project's own fields — its name, its icon and its description",
        )
        assertEquals(
            "Work",
            text("SELECT name FROM profiles WHERE id = 'pr1'"),
            "the profile the rows belong to",
        )
        assertEquals(
            "t1|p1",
            text("SELECT task_id || '|' || project_id FROM notes WHERE id = 'n1'"),
            "the note still points at its task and its project",
        )
        assertEquals(
            "n1",
            text("SELECT parent_note_id FROM notes WHERE id = 'n2'"),
            "the note inside the note",
        )
        assertEquals(
            "Errands|errands|2",
            text("SELECT name || '|' || name_normalized || '|' || color FROM tags WHERE id = 'g1'"),
            "the tag's own fields — its name, its normalised name and its colour",
        )
        assertEquals(
            "r1|t1|30",
            text("SELECT id || '|' || task_id || '|' || offset_minutes FROM task_reminders WHERE id = 'r1'"),
            "the reminder, its task and its offset",
        )
        assertEquals(
            "c1|t1",
            text("SELECT id || '|' || task_id FROM checklist_items WHERE id = 'c1'"),
            "the checklist row and the task it belongs to",
        )
        assertEquals(
            "Rent|rent",
            text("SELECT name || '|' || query_string FROM saved_searches WHERE id = 's1'"),
            "the saved search",
        )
        assertEquals(
            "My day",
            text("SELECT name FROM agenda_views WHERE id = 'av1'"),
            "the agenda view",
        )
        assertEquals(
            "My day|{\"title\":\"My day\",\"sections\":[]}",
            text("SELECT name || '|' || sections_json FROM agenda_views WHERE id = 'av1'"),
            "the saved view's own definition — a setting the user arranged, not a row of content",
        )
        assertEquals(
            "te1|t1|Work",
            text("SELECT id || '|' || task_id || '|' || kind FROM time_entries WHERE id = 'te1'"),
            "the time entry, its task and its kind",
        )
    }

    /** The links between the rows: the rows are there, but are they still connected? */
    private suspend fun assertTheLinksSurvived() {
        assertEquals(
            "g1",
            text("SELECT tag_id FROM task_tags WHERE task_id = 't1'"),
            "the tag the task carries — the join table is what a tag on a task is",
        )
        assertEquals(
            "t3|t1|BLOCKS",
            text("SELECT task_id || '|' || depends_on_task_id || '|' || verb FROM task_dependencies"),
            "the dependency between two tasks",
        )
        assertEquals(
            "0",
            text("SELECT COUNT(*) FROM pragma_foreign_key_check"),
            "no foreign key may be broken after the upgrade",
        )
    }

    /** The attachment row, and the bytes of the file that row names. */
    private suspend fun assertTheAttachmentFileSurvived(attachment: File) {
        assertEquals(
            "receipt.pdf|13|application/pdf",
            text("SELECT title || '|' || file_size_bytes || '|' || mime_type FROM attachments WHERE id = 'a1'"),
            "the attachment row, its size and its type",
        )
        assertEquals(
            sha256(ATTACHMENT_BYTES),
            sha256(attachment.readBytes()),
            "the bytes of the attachment file must be the bytes the upgrade found — the row " +
                "surviving is not the attachment surviving",
        )
    }

    @Test
    fun `an incomplete database at the released schema is refused, not replaced`() =
        runTest {
            fixture.connect().use { connection ->
                applyExportedSchema(RELEASED_SCHEMA, connection)
                for (statement in PopulatedFixture.statements(PopulatedFixture.RELEASED_FILE_NAME)) {
                    connection.execSQL(statement)
                }
                // The table the first step of the chain adds a column to is gone.
                connection.execSQL("DROP TABLE tasks")
            }

            val failure = assertFailsWith<Exception> { openHead() }
            assertTrue(
                failure.message.orEmpty().isNotEmpty(),
                "the refusal has to say something — a silent failure reads as an empty account",
            )

            assertEquals(
                "Kitchen plan",
                rawText("SELECT title FROM notes WHERE id = 'n1'"),
                "a database the chain cannot carry must still hold its rows — a refusal is not a wipe",
            )
        }

    /**
     * The setting the user changed survives the upgrade.
     *
     * The database is only half of what an update touches. The settings live in a
     * file of their own, and a user who chose the dark theme must still be in it
     * after a newer build was installed over them — the migration chain never
     * sees that file, so a chain that is right can still leave the user in the
     * light theme without anything failing.
     *
     * The file is the one the desktop build writes —
     * `.singularity-todo/user_settings.preferences_pb` under the application root
     * — and the value is written and read through the production repository, so
     * the guard is about the app's own behaviour and not about a test-only store.
     */
    @Test
    fun `a user setting survives the upgrade`() =
        runTest {
            val settingsFile = userSettingsFile()

            writeThemeMode(settingsFile, ThemeMode.Dark)

            val attachment = File(fixture.directory(), "receipt.pdf")
            attachment.writeBytes(ATTACHMENT_BYTES)
            fixture.connect().use { connection ->
                applyExportedSchema(RELEASED_SCHEMA, connection)
                plantReleased(connection, attachment)
            }

            openHead()

            assertEquals(
                ThemeMode.Dark,
                readThemeMode(settingsFile),
                "the theme the user chose must survive the upgrade — the settings file is not " +
                    "the database's business, and an update that loses it loses the user's choice",
            )
        }

    /** The settings file of the desktop build, under the application root this test owns. */
    private fun userSettingsFile(): File {
        val directory = File(fixture.directory(), ".singularity-todo")
        directory.mkdirs()
        return File(directory, "user_settings.preferences_pb")
    }

    /**
     * Writes the theme through the production repository, and closes that store.
     *
     * The store that wrote the value is closed before the caller opens the next
     * one: two stores of one file at the same time is what DataStore refuses, and
     * the value has to be read by a store that was not there before the upgrade.
     */
    private suspend fun writeThemeMode(
        file: File,
        mode: ThemeMode,
    ) {
        withStore(file) { store ->
            DataStoreAppearanceSettingsRepository(store).setThemeMode(mode)
        }
    }

    /** Reads the theme through the production repository, in a store of its own. */
    private suspend fun readThemeMode(file: File): ThemeMode =
        withStore(file) { store ->
            DataStoreAppearanceSettingsRepository(store).themeMode.first()
        }

    /**
     * Opens the settings file, hands the store to [block], and closes the store afterwards.
     *
     * The store lives in a scope the test owns, and the scope is cancelled and
     * joined before the call returns: a store that outlived the test would keep
     * the file, and the next test would meet it there.
     */
    private suspend fun <T> withStore(
        file: File,
        block: suspend (DataStore<Preferences>) -> T,
    ): T {
        // No dispatcher of its own: the scope runs on the default one, which is
        // enough for a store that reads and writes one small file.
        val scope = CoroutineScope(SupervisorJob())
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
            return block(store)
        } finally {
            scope.cancel()
            scope.coroutineContext[Job]?.join()
        }
    }

    /**
     * Plants the rows of the released schema, and points the attachment row at the file.
     *
     * The rows are in one file that the Android tier reads too. The path of the
     * attachment file is not: it is a path in the directory this test owns, so the
     * row is pointed at it here.
     */
    private fun plantReleased(
        connection: SQLiteConnection,
        attachment: File,
    ) {
        for (statement in PopulatedFixture.statements(PopulatedFixture.RELEASED_FILE_NAME)) {
            connection.execSQL(statement)
        }
        connection.execSQL(
            "UPDATE attachments SET local_path = '${attachment.absolutePath}', " +
                "checksum = '${sha256(ATTACHMENT_BYTES)}' WHERE id = 'a1'",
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

    /** The first column of the one row the query returns, as text. */
    private suspend fun text(sql: String): String {
        val database = fixture.database()
        return database.useConnection(isReadOnly = true) { transactor ->
            transactor.usePrepared(sql) { statement ->
                singleText(statement, sql, "the upgraded database")
            }
        }
    }

    /**
     * The first column of the one row the query returns, read from the file itself.
     *
     * A file Room refused to open is still a file with rows in it, and the question
     * the refusal has to answer is whether those rows are still there.
     */
    private fun rawText(sql: String): String {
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

    /** The SHA-256 of the bytes, as the attachment row stores it. */
    private fun sha256(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { it.toUByte().toString(16).padStart(2, '0') }
}
