package com.singularity.todo.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room3.testing.MigrationTestHelper
import androidx.sqlite.execSQL
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.MediumTest
import androidx.test.platform.app.InstrumentationRegistry
import com.singularity.todo.core.database.contract.createSqlDriver
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.settings.ThemeMode
import com.singularity.todo.testing.InstrumentedTestBase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/**
 * A populated database, carried from the oldest supported schema to the head — on a device.
 *
 * ## What the JVM tier proves, and what this adds
 *
 * The JVM tier carries a populated database through the whole chain and reads the
 * rows back (PopulatedUpgradeTest). That proves the migrations — the chain, the
 * backfills, the rebuilds.
 *
 * It runs on the JVM, and a migration is the one thing in this app that a user
 * meets on a device: the same bundled SQLite the app ships opens the file there,
 * but on the device's filesystem, with the device's page size and the device's
 * process behind it — none of which the JVM tier sees. A chain that works on the
 * JVM and breaks on a device is not a hypothetical — it is what an upgrade bug
 * looks like from the user's side.
 *
 * So the same claim is made here, on the device, against the same exported
 * schema and the same rows: a database of the oldest supported version, holding
 * the rows a user would have had, is opened through Room — which runs the chain
 * and then validates the schema it produced — and what comes out is compared
 * with what went in.
 *
 * ## The fixture is Room's own export, and Room's own helper builds it
 *
 * The DDL of the old version is not written here. [MigrationTestHelper] builds
 * the database from Room's own export of that version — the export the JVM
 * fixture applies, packaged into the test APK as an asset — so the fixture is
 * what a user of that version had, and the DDL cannot drift from the export
 * because nobody writes it twice.
 *
 * The rows come from one file, `core-database/fixtures/oldest-v5.sql`, which the
 * JVM tier reads too: two copies of a fixture are two answers to "what did the
 * database hold", and only one of them gets updated when the answer changes.
 *
 * ## The second fixture, at the version before the `tasks` table is rebuilt
 *
 * The oldest schema is the first version the chain can carry, and it predates
 * half the tables. The step that rebuilds the `tasks` table (Migration45To46)
 * is where a link to a task can be lost: the table is dropped and recreated,
 * and the note that points at a task loses that point when the foreign key
 * fires. The JVM tier proves that on the JVM — and a rebuild is exactly the
 * kind of step a device may answer differently (its filesystem, its page size,
 * its process), so the same rows are carried here as well, from the version
 * that has them.
 *
 * Those rows live in their own file, `core-database/fixtures/relationships-v45.sql`,
 * which the JVM tier reads too — the same one file, two tiers rule.
 *
 * ## What is asserted
 *
 * The rows, the links between them, the foreign keys, the unique indices and the
 * full-text index — and the schema Room validated, through the identity hash the
 * head export declares. One loss is asserted rather than prevented: the queue
 * tables are emptied by the step that gives the outbox an owner
 * (Migration37To38), because a queued patch that predates the column cannot be
 * attributed to an account.
 */
@RunWith(AndroidJUnit4::class)
@MediumTest
@Suppress("NoRunBlocking") // Instrumented test: the database seam is a suspend API.
class AndroidDatabaseUpgradeTest : InstrumentedTestBase() {
    private val context: Context = ApplicationProvider.getApplicationContext()

    /**
     * The assets of the *test* APK, which is where the exported schemas and the
     * fixture rows are packaged.
     *
     * The app's own context is the app's assets — neither the exports nor the
     * rows are in it.
     */
    private val assets = InstrumentationRegistry.getInstrumentation().context.assets

    private var database: AppDatabase? = null

    /**
     * Room's own migration test helper.
     *
     * It builds the old database from the exported schema — the DDL, the indices
     * and the setup queries, in the order Room itself writes them — instead of a
     * hand-written parser of the same export. As a rule it also closes the
     * connections it opened when the test ends.
     */
    @get:Rule
    val helper =
        MigrationTestHelper(
            instrumentation = InstrumentationRegistry.getInstrumentation(),
            file = fixtureFile(),
            driver = createSqlDriver(),
            databaseClass = AppDatabase::class,
        )

    @After
    fun tearDown() {
        database?.close()
        database = null
        deleteFixtureFiles()
    }

    @Test
    fun theOldestSupportedSchemaReachesTheHeadWithTheDataItHeld() =
        runBlocking {
            plant(OLDEST_SUPPORTED_SCHEMA_VERSION, fixtureStatements())

            val head = openHead()

            assertTheSchemaIsTheHeadSchema(head)
            assertTheRowsSurvived(head)
            assertTheLinksSurvived(head)
            assertTheIndexesAreThere(head)
        }

    @Test
    fun theRelationshipsOfTheVersionBeforeTheTasksAreRebuiltReachTheHeadWithTheDataTheyHeld() =
        runBlocking {
            plant(RELATIONSHIP_VERSION, relationshipStatements())

            val head = openHead()

            assertTheRelationshipsSurvived(head)
        }

    /**
     * The schema the last published release wrote, carried to the head on a device.
     *
     * The two fixtures above answer older questions. This one answers the question
     * an existing installation asks: the release a user is running today is v54, and
     * the update the runbook tells people to do installs a newer build over it.
     */
    @Test
    fun theReleasedSchemaReachesTheHeadWithTheDataItHeld() =
        runBlocking {
            val attachment = attachmentFile()
            plant(RELEASED_VERSION, releasedStatements(), attachment)

            val head = openHead()

            assertTheSchemaIsTheHeadSchema(head)
            assertTheReleasedRowsSurvived(head)
            assertTheReleasedLinksSurvived(head)
            assertTheAttachmentFileSurvived(head, attachment)
        }

    /**
     * A database at the released schema whose `tasks` table is missing is refused, not wiped.
     *
     * The first step of the chain adds a column to that table, so a database without it
     * cannot be carried. The refusal has to be a refusal: the rows that are still there
     * have to stay there, and no empty database may appear in their place.
     */
    @Test
    fun theIncompleteDatabaseAtTheReleasedSchemaIsRefusedNotWiped() =
        runBlocking {
            plant(RELEASED_VERSION, releasedStatements())
            dropTable(fixtureFile(), "tasks")

            val failure =
                runCatching {
                    openHead()
                }.exceptionOrNull()
            assertTrue(
                "a database the chain cannot carry must be refused, was: $failure",
                failure != null,
            )
            assertTrue(
                "the refusal has to say something — a silent failure reads as an empty account",
                failure?.message.orEmpty().isNotEmpty(),
            )
            assertEquals(
                "a database the chain cannot carry must still hold its rows — a refusal is not a wipe",
                "Kitchen plan",
                rawText("SELECT title FROM notes WHERE id = 'n1'"),
            )
        }

    /**
     * The setting the user changed survives the upgrade, on a device.
     *
     * The database is only half of what an update touches. The settings live in a
     * file of their own, and a user who chose the dark theme must still be in it
     * after a newer build was installed over them — the migration chain never sees
     * that file, so a chain that is right can still leave the user in the light
     * theme without anything failing.
     *
     * The file is the one the app writes on a device —
     * `filesDir/user_settings.preferences_pb` — and the value is written and read
     * through the production repository, so the guard is about the app's own
     * behaviour and not about a test-only store.
     */
    @Test
    fun theUserSettingSurvivesTheUpgrade() =
        runBlocking {
            val appearance = DeviceUserSettings.appearance()
            val themeBefore = appearance.themeMode.first()
            try {
                appearance.setThemeMode(ThemeMode.Dark)

                plant(RELEASED_VERSION, releasedStatements())
                openHead()

                assertEquals(
                    "the theme the user chose must survive the upgrade — the settings file is not " +
                        "the database's business, and an update that loses it loses the user's choice",
                    ThemeMode.Dark,
                    DeviceUserSettings.readThemeMode(context),
                )
            } finally {
                // The theme the device had before this test — the app under test keeps
                // using it, and a test that left the device in a dark theme would change
                // what the tests after it see.
                appearance.setThemeMode(themeBefore)
            }
        }

    /** The rows of the profile, with the values that are not the defaults. */
    private suspend fun assertTheReleasedRowsSurvived(head: AppDatabase) {
        assertTheReleasedTaskRowsSurvived(head)
        assertTheReleasedArrangedRowsSurvived(head)
    }

    /** The tasks: the values a user set on them, and the column the chain added. */
    private suspend fun assertTheReleasedTaskRowsSurvived(head: AppDatabase) {
        assertEquals(
            "the task, its priority, its dates and its pin — the values a user set",
            "Pay the rent|High|2026-12-20|2026-12-18|1",
            text(
                head,
                "SELECT title || '|' || priority || '|' || due_date || '|' || start_date || '|' || is_pinned " +
                    "FROM tasks WHERE id = 't1'",
            ),
        )
        assertEquals(
            "the subtask still hangs under its task — the hierarchy is a link, not a title",
            "t1",
            text(head, "SELECT parent_task_id FROM tasks WHERE id = 't2'"),
        )
        assertEquals(
            "the finished task is still finished",
            "1500",
            text(head, "SELECT completed_at FROM tasks WHERE id = 't3'"),
        )
        assertEquals(
            "the deferred task is still deferred",
            "1",
            text(head, "SELECT someday FROM tasks WHERE id = 't4'"),
        )
        assertEquals(
            "the column the chain added must have its default on the rows that were there before it",
            "0",
            text(head, "SELECT sort_order FROM tasks WHERE id = 't1'"),
        )
    }

    /** The rows around the tasks: the profile, and everything a user arranged. */
    private suspend fun assertTheReleasedArrangedRowsSurvived(head: AppDatabase) {
        assertEquals(
            "the project still hangs under its parent project",
            "p0",
            text(head, "SELECT parent_id FROM projects WHERE id = 'p1'"),
        )
        assertEquals(
            "the project's own fields — its name, its icon and its description",
            "Kitchen|🍳|The room we rebuilt",
            text(head, "SELECT name || '|' || icon || '|' || description FROM projects WHERE id = 'p1'"),
        )
        assertEquals("the profile the rows belong to", "Work", text(head, "SELECT name FROM profiles WHERE id = 'pr1'"))
        assertEquals(
            "the note still points at its task and its project",
            "t1|p1",
            text(head, "SELECT task_id || '|' || project_id FROM notes WHERE id = 'n1'"),
        )
        assertEquals(
            "the note inside the note",
            "n1",
            text(head, "SELECT parent_note_id FROM notes WHERE id = 'n2'"),
        )
        assertEquals(
            "the tag's own fields — its name, its normalised name and its colour",
            "Errands|errands|2",
            text(head, "SELECT name || '|' || name_normalized || '|' || color FROM tags WHERE id = 'g1'"),
        )
        assertEquals(
            "the reminder, its task and its offset",
            "r1|t1|30",
            text(head, "SELECT id || '|' || task_id || '|' || offset_minutes FROM task_reminders WHERE id = 'r1'"),
        )
        assertEquals(
            "the checklist row and the task it belongs to",
            "c1|t1",
            text(head, "SELECT id || '|' || task_id FROM checklist_items WHERE id = 'c1'"),
        )
        assertEquals(
            "the saved search",
            "Rent|rent",
            text(head, "SELECT name || '|' || query_string FROM saved_searches WHERE id = 's1'"),
        )
        assertEquals("the agenda view", "My day", text(head, "SELECT name FROM agenda_views WHERE id = 'av1'"))
        assertEquals(
            "the saved view's own definition — a setting the user arranged, not a row of content",
            "My day|{\"title\":\"My day\",\"sections\":[]}",
            text(head, "SELECT name || '|' || sections_json FROM agenda_views WHERE id = 'av1'"),
        )
        assertEquals(
            "the time entry, its task and its kind",
            "te1|t1|Work",
            text(head, "SELECT id || '|' || task_id || '|' || kind FROM time_entries WHERE id = 'te1'"),
        )
    }

    /** The links between the rows: the rows are there, but are they still connected? */
    private suspend fun assertTheReleasedLinksSurvived(head: AppDatabase) {
        assertEquals(
            "the tag the task carries — the join table is what a tag on a task is",
            "g1",
            text(head, "SELECT tag_id FROM task_tags WHERE task_id = 't1'"),
        )
        assertEquals(
            "the dependency between two tasks",
            "t3|t1|BLOCKS",
            text(head, "SELECT task_id || '|' || depends_on_task_id || '|' || verb FROM task_dependencies"),
        )
        assertEquals(
            "no foreign key may be broken after the upgrade",
            "0",
            text(head, "SELECT COUNT(*) FROM pragma_foreign_key_check"),
        )
    }

    /** The attachment row, and the bytes of the file that row names. */
    private suspend fun assertTheAttachmentFileSurvived(
        head: AppDatabase,
        attachment: File,
    ) {
        assertEquals(
            "the attachment row, its size and its type",
            "receipt.pdf|13|application/pdf",
            text(head, "SELECT title || '|' || file_size_bytes || '|' || mime_type FROM attachments WHERE id = 'a1'"),
        )
        assertEquals(
            "the bytes of the attachment file must be the bytes the upgrade found — the row " +
                "surviving is not the attachment surviving",
            sha256(ATTACHMENT_BYTES),
            sha256(attachment.readBytes()),
        )
    }

    /**
     * The links the step that rebuilds the `tasks` table can lose.
     *
     * The note that points at its task, the dependency and the verb it was
     * written with, the profile, the sync bookkeeping and the annotation on
     * the attachment — and the foreign keys, which are what the rebuild runs
     * against.
     */
    private suspend fun assertTheRelationshipsSurvived(head: AppDatabase) {
        assertEquals(
            "the note must still point at its task — the step that rebuilds the `tasks` table " +
                "must not take the note's point with it",
            "t1",
            text(head, "SELECT task_id FROM notes WHERE id = 'n1'"),
        )
        assertEquals(
            "the dependency and the verb it was written with",
            "t1|t2|BLOCKS",
            text(head, "SELECT task_id || '|' || depends_on_task_id || '|' || verb FROM task_dependencies"),
        )
        assertEquals("the profile", "Work", text(head, "SELECT name FROM profiles WHERE id = 'pr1'"))
        assertEquals(
            "the sync bookkeeping — which owner, which profile, how far it got",
            "u1|pr1|42",
            text(head, "SELECT owner_id || '|' || profile_id || '|' || last_lsn FROM sync_state"),
        )
        assertEquals(
            "the annotation and the attachment it marks",
            "an1|a1|u1|0|10",
            text(
                head,
                "SELECT id || '|' || attachment_id || '|' || user_id || '|' || range_start || '|' || range_end " +
                    "FROM attachment_annotations WHERE id = 'an1'",
            ),
        )
        assertEquals(
            "no foreign key may be broken after the upgrade — the rebuild of the `tasks` table " +
                "is what would break them",
            "0",
            text(head, "SELECT COUNT(*) FROM pragma_foreign_key_check"),
        )
    }

    /** The schema Room validated: the chain produced exactly the head's schema. */
    private suspend fun assertTheSchemaIsTheHeadSchema(head: AppDatabase) {
        assertEquals(
            "the upgraded database must carry the identity hash of the head schema — " +
                "Room accepts the schema only if the chain produced exactly it",
            identityHashOf(SCHEMA_VERSION),
            text(head, "SELECT identity_hash FROM room_master_table WHERE id = 42"),
        )
    }

    /** The rows the fixture planted, read back from the upgraded database. */
    private suspend fun assertTheRowsSurvived(head: AppDatabase) {
        assertValue("Pay the rent", text(head, "SELECT title FROM tasks WHERE id = 't1'"), "the task title")
        assertValue("High", text(head, "SELECT priority FROM tasks WHERE id = 't1'"), "the task priority")
        assertValue("Task", text(head, "SELECT kind FROM tasks WHERE id = 't1'"), "the task kind")
        assertValue("p1", text(head, "SELECT project_id FROM tasks WHERE id = 't1'"), "the task's project")
        assertValue("1000", text(head, "SELECT created_at FROM tasks WHERE id = 't1'"), "the task's timestamp")
        assertValue("u1", text(head, "SELECT user_id FROM tasks WHERE id = 't1'"), "the task's owner")
        assertValue(
            "LOCAL_ONLY",
            text(head, "SELECT sync_status FROM tasks WHERE id = 't1'"),
            "the task's sync",
        )
        assertValue("Home", text(head, "SELECT name FROM projects WHERE id = 'p1'"), "the project name")
        assertValue("Rent note", text(head, "SELECT title FROM notes WHERE id = 'n1'"), "the note title")
        assertValue("Errands", text(head, "SELECT name FROM tags WHERE id = 'g1'"), "the tag name")
        assertEquals(
            "the tag's normalized name — the column the uniqueness is built on",
            "errands",
            text(head, "SELECT name_normalized FROM tags WHERE id = 'g1'"),
        )
    }

    /** The links between the rows: the rows are there, but are they still connected? */
    private suspend fun assertTheLinksSurvived(head: AppDatabase) {
        assertEquals(
            "the checklist row and the task it belongs to",
            "c1|t1",
            text(head, "SELECT id || '|' || task_id FROM checklist_items WHERE id = 'c1'"),
        )
        assertEquals(
            "the reminder, its task and its offset",
            "r1|t1|30",
            text(
                head,
                "SELECT id || '|' || task_id || '|' || offset_minutes FROM task_reminders WHERE id = 'r1'",
            ),
        )
        assertEquals(
            "the attachment, its task and its metadata",
            "a1|t1|abc|image/png",
            text(
                head,
                "SELECT id || '|' || task_id || '|' || checksum || '|' || mime_type " +
                    "FROM attachments WHERE id = 'a1'",
            ),
        )
        assertValue("2", text(head, "SELECT COUNT(*) FROM task_tags"), "both tag links")
        assertEquals(
            "the tag the task carries",
            "g2",
            text(head, "SELECT tag_id FROM task_tags WHERE task_id = 't1'"),
        )
    }

    /** The indices the chain builds, the one loss it declares, and the foreign keys. */
    private suspend fun assertTheIndexesAreThere(head: AppDatabase) {
        assertEquals(
            "the full-text index must find the task the upgrade carried",
            "1",
            text(head, "SELECT COUNT(*) FROM tasks_fts WHERE tasks_fts MATCH 'rent'"),
        )
        assertEquals(
            "the full-text index over the notes must find the note the upgrade carried",
            "1",
            text(head, "SELECT COUNT(*) FROM notes_fts WHERE notes_fts MATCH 'note'"),
        )
        assertEquals(
            "the full-text index over the projects must find the project the upgrade carried",
            "1",
            text(head, "SELECT COUNT(*) FROM projects_fts WHERE projects_fts MATCH 'home'"),
        )
        assertEquals(
            "the full-text index over the tags must find the tag the upgrade carried",
            "1",
            text(head, "SELECT COUNT(*) FROM tags_fts WHERE tags_fts MATCH 'errands'"),
        )
        assertEquals(
            "the unique index on the normalized tag name must be there after the upgrade — " +
                "the step that creates it is a manual migration",
            "1",
            text(
                head,
                "SELECT COUNT(*) FROM pragma_index_list('tags') " +
                    "WHERE name = 'index_tags_user_id_name_normalized' AND \"unique\" = 1",
            ),
        )
        val duplicate = runCatchingCancellable { insertDuplicateLiveTag(head) }.exceptionOrNull()
        assertTrue(
            "a second live tag with the same normalized name must be refused by the unique " +
                "index, was: $duplicate",
            duplicate != null && duplicate.message.orEmpty().contains("UNIQUE", ignoreCase = true),
        )
        assertEquals(
            "the queue is empty after the upgrade: a patch that predates the owner column " +
                "cannot be attributed to an account — see Migration37To38",
            "0",
            text(head, "SELECT COUNT(*) FROM sync_outbox"),
        )
        assertEquals(
            "no foreign key may be broken after the upgrade",
            "0",
            text(head, "SELECT COUNT(*) FROM pragma_foreign_key_check"),
        )
    }

    @Test
    fun theDatabaseTheChainCannotCarryIsRefusedNotWiped() =
        runBlocking {
            plant(
                OLDEST_SUPPORTED_SCHEMA_VERSION - 1,
                listOf(
                    "INSERT INTO tasks (id, title, priority, kind, someday, is_pinned, created_at, " +
                        "updated_at, user_id, server_version, sync_status) VALUES ('t1', 'Pay the rent', " +
                        "'High', 'Task', 0, 0, 1000, 1000, 'u1', 0, 'LOCAL_ONLY')",
                ),
            )

            val failure =
                runCatching {
                    openHead()
                }.exceptionOrNull()
            assertTrue(
                "a database the chain cannot carry must be refused, was: $failure",
                failure is IllegalStateException,
            )
            assertEquals(
                "a database the chain cannot carry must still hold its rows — a refusal is not a wipe",
                "Pay the rent",
                rawText("SELECT title FROM tasks WHERE id = 't1'"),
            )
        }

    /**
     * A query that returns no row is a failure, not an empty string.
     *
     * The row the query looked for is gone, and reading that loss as a value
     * would let it pass for one — the JVM tier's helper refuses it for the
     * same reason, and this is the device tier's half of that contract.
     */
    @Test
    fun aQueryThatReturnsNoRowIsAFailureAndNotAValue() =
        runBlocking {
            plant(OLDEST_SUPPORTED_SCHEMA_VERSION, fixtureStatements())

            val head = openHead()

            val failure =
                runCatching {
                    text(head, "SELECT title FROM tasks WHERE id = 'no-such-task'")
                }.exceptionOrNull()
            assertTrue(
                "a query that returns no row must fail the check — the row it expected is " +
                    "gone, and an empty string would pass for it, was: $failure",
                failure != null,
            )
            assertTrue(
                "the failure must say that the query returned no row, was: $failure",
                failure?.message.orEmpty().contains("returned none"),
            )
        }

    /**
     * A query that returns more than one row is a failure too.
     *
     * There is no single first column to speak of, and a check that read the
     * first row anyway would pass a duplicated dependency or a second task
     * that the upgrade had no business creating.
     */
    @Test
    fun aQueryThatReturnsMoreThanOneRowIsAFailure() =
        runBlocking {
            plant(OLDEST_SUPPORTED_SCHEMA_VERSION, fixtureStatements())

            val head = openHead()

            val failure =
                runCatching {
                    text(head, "SELECT title FROM tasks")
                }.exceptionOrNull()
            assertTrue(
                "a query that returns more than one row must fail the check, was: $failure",
                failure != null,
            )
            assertTrue(
                "the failure must say that the query returned more than one row, was: $failure",
                failure?.message.orEmpty().contains("returned more"),
            )
        }

    /**
     * Opens the database through Room, which runs the whole chain.
     *
     * The chain that runs is the production one: [AppDatabaseFactory] is the
     * single registration of the migrations, and this test does not keep a
     * second list of its own.
     *
     * Building the database object does not open the file: Room opens on the
     * first query, and the query is what runs the chain.
     */
    private suspend fun openHead(): AppDatabase {
        val opened = AppDatabaseFactory.build(createSqlDriver(), fixtureFile().absolutePath)
        database = opened
        opened.taskDao().getById("__upgrade_probe__")
        return opened
    }

    /**
     * The first column of the one row the query returns, as text.
     *
     * The contract is the JVM tier's, and it is strict on purpose: the query
     * must return exactly one row. A query that returns none has lost the row
     * it expected — and reading that loss as an empty string would let it pass
     * for the value — and a query that returns more than one has no single
     * first column to speak of. Both are failures, and both say what they are.
     *
     * A SQL NULL reads as the text `null`, which is what SQLite itself prints
     * for it, and an empty string stays the empty string it is: the three are
     * three things.
     */
    private suspend fun text(
        database: AppDatabase,
        sql: String,
    ): String =
        database.useConnection(isReadOnly = true) { transactor ->
            transactor.usePrepared(sql) { statement ->
                if (!statement.step()) {
                    fail("the query must return exactly one row, and it returned none — $sql")
                }
                val value = if (statement.isNull(0)) "null" else statement.getText(0)
                if (statement.step()) {
                    fail("the query must return exactly one row, and it returned more — $sql")
                }
                value
            }
        }

    /**
     * Inserts a second live tag carrying the normalized name of the planted one.
     *
     * The point is the refusal: an index is only observable by running a
     * statement against it, so the unique index is checked by the statement it
     * is there to refuse.
     *
     * The raw name is written in another case than the planted tag's, so the
     * row differs from the planted one in the name a person typed and agrees
     * with it in the normalized one. An index over the raw name would accept
     * this row, and the two tags would be the same label twice — so the
     * refusal is the normalized name's doing, not the raw name's.
     */
    private suspend fun insertDuplicateLiveTag(database: AppDatabase) {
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
     * Asserts that a query returned [expected].
     *
     * JUnit takes the message first, the JVM tier takes it last — this helper
     * keeps the argument order of the test bodies the same as the JVM tier's,
     * so a claim reads the same in both.
     */
    private fun assertValue(
        expected: String,
        actual: String,
        message: String,
    ) = assertEquals(message, expected, actual)

    /**
     * The first column of the first row the query returns, read from the file
     * itself rather than through Room.
     *
     * A file Room refused to open is still a file with rows in it, and the
     * question the refusal has to answer is whether those rows are still there.
     * Room cannot be asked: it is the thing that refused.
     *
     * The contract is the same one [text] holds to: exactly one row, a NULL
     * read as the text `null`, and a missing row a failure rather than an
     * empty string.
     */
    private fun rawText(sql: String): String {
        val connection =
            SQLiteDatabase.openDatabase(
                fixtureFile().absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY,
            )
        return connection.use { database ->
            database.rawQuery(sql, null).use { cursor ->
                if (!cursor.moveToFirst()) {
                    fail("the query must return exactly one row, and it returned none — $sql")
                }
                val value = if (cursor.isNull(0)) "null" else cursor.getString(0)
                if (cursor.moveToNext()) {
                    fail("the query must return exactly one row, and it returned more — $sql")
                }
                value
            }
        }
    }

    /**
     * Builds the database a user of [version] would have had, with [statements] in it.
     *
     * The schema is Room's own export of that version, applied by Room's own
     * helper — the DDL, the indices and the setup queries, in the order Room
     * writes them. The helper needs the file to be absent, so the fixture is
     * deleted first: a database that already exists would be opened rather
     * than created, and the old rows would still be in it.
     */
    private suspend fun plant(
        version: Int,
        statements: List<String>,
        attachment: File? = null,
    ) {
        deleteFixtureFiles()
        fixtureFile().parentFile?.mkdirs()
        val connection = helper.createDatabase(version)
        try {
            for (statement in statements) {
                connection.execSQL(statement)
            }
            if (attachment != null) {
                connection.execSQL(
                    "UPDATE attachments SET local_path = '${attachment.absolutePath}', " +
                        "checksum = '${sha256(ATTACHMENT_BYTES)}' WHERE id = 'a1'",
                )
            }
        } finally {
            connection.close()
        }
    }

    /**
     * Drops a table of the planted database.
     *
     * The file is opened for writing without Room's runtime: the point is to make the
     * database incomplete *before* the chain sees it.
     */
    private fun dropTable(
        file: File,
        table: String,
    ) {
        val connection = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        connection.use { it.execSQL("DROP TABLE $table") }
    }

    /** The file the attachment row names, with the bytes it must still hold after the upgrade. */
    private fun attachmentFile(): File = File(context.filesDir, "receipt.pdf").apply { writeBytes(ATTACHMENT_BYTES) }

    /** The SHA-256 of the bytes, as the attachment row stores it. */
    private fun sha256(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { it.toUByte().toString(16).padStart(2, '0') }

    /**
     * The rows a user of the oldest supported schema would have had.
     *
     * They live in one file that the JVM tier reads as well — the fixture is
     * not written twice, so the two tiers cannot carry different databases and
     * call it the same claim.
     */
    private fun fixtureStatements(): List<String> = statementsOf(FIXTURE_ASSET)

    /**
     * The rows a user of the version before the `tasks` table is rebuilt would have had.
     *
     * They live in their own file, which the JVM tier reads too — the same rows on both
     * tiers, so the two cannot carry different databases and call it the same claim.
     */
    private fun relationshipStatements(): List<String> = statementsOf(RELATIONSHIP_FIXTURE_ASSET)

    /**
     * The rows a user of the last published release would have had.
     *
     * They live in their own file, which the JVM tier reads too — the same rows on both
     * tiers, so the two cannot carry different databases and call it the same claim.
     */
    private fun releasedStatements(): List<String> = statementsOf(RELEASED_FIXTURE_ASSET)

    /** The statements of a fixture asset, in the order they are planted. */
    private fun statementsOf(asset: String): List<String> =
        assets
            .open(asset)
            .bufferedReader(Charsets.UTF_8)
            .use { reader -> reader.readText() }
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("--") }
            .map { it.removeSuffix(";") }

    /**
     * The identity hash the export of [version] declares.
     *
     * The one thing read out of the export here is the hash: Room itself
     * validates the schema it finds, and this is that check written down.
     */
    private fun identityHashOf(version: Int): String {
        val text =
            assets
                .open("$EXPORT_DIRECTORY/$version.json")
                .bufferedReader()
                .use { reader -> reader.readText() }
        return JSONObject(text).getJSONObject("database").getString("identityHash")
    }

    /** The file the fixture lives in. */
    private fun fixtureFile(): File = context.getDatabasePath(FIXTURE_NAME)

    /** Removes the fixture and the files SQLite keeps beside it. */
    private fun deleteFixtureFiles() {
        listOf(FIXTURE_NAME, "$FIXTURE_NAME-wal", "$FIXTURE_NAME-shm", "$FIXTURE_NAME-journal")
            .forEach { name -> context.getDatabasePath(name).delete() }
    }

    private companion object {
        /** The name of the fixture file, in the app's own databases directory. */
        const val FIXTURE_NAME = "android-upgrade-fixture.db"

        /** Where the exported schemas sit inside the test APK. */
        const val EXPORT_DIRECTORY = "com.singularity.todo.core.database.AppDatabase"

        /** The rows of the populated fixture, as an asset of the test APK. */
        const val FIXTURE_ASSET = "oldest-v5.sql"

        /** The rows of the relationship fixture, as an asset of the test APK. */
        const val RELATIONSHIP_FIXTURE_ASSET = "relationships-v45.sql"

        /** The version whose rows carry the dependencies, the profiles and the links. */
        const val RELATIONSHIP_VERSION = 45

        /** The schema the last published release wrote — v0.2.2 shipped v54. */
        const val RELEASED_VERSION = 54

        /** The rows of the fixture of the last published release, as an asset of the test APK. */
        const val RELEASED_FIXTURE_ASSET = "released-v54.sql"

        /** The bytes of the attachment file the row names. */
        val ATTACHMENT_BYTES = "%PDF-1.4 rent".toByteArray(Charsets.US_ASCII)
    }
}
