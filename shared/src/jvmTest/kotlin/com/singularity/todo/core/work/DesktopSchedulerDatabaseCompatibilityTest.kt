@file:Suppress("NoRunBlocking")

package com.singularity.todo.core.work

import co.touchlab.kermit.Logger
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.SCHEMA_VERSION
import com.singularity.todo.core.database.TaskTagCrossRef
import com.singularity.todo.core.database.applyExportedSchema
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.test.fakes.FakeClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * The scheduler's tables and the application's own Room schema, in one file.
 *
 * ## What this proves, and what it cannot
 *
 * The scheduler writes its tables into the application's own database — the backend
 * creates them with raw SQL after the application's database has opened. Two things
 * follow from that, and both are load-bearing for the cutover:
 *
 * - the **application's own schema does not change**: no table of the application is
 *   touched, the version of the file does not change, and the identity hash Room wrote
 *   into the file is the one that is still there afterwards;
 * - a **build that knows only the application's schema still opens the file**: the extra
 *   tables are not its own, and Room does not mind them — which is what makes a
 *   downgrade survivable.
 *
 * The tests below prove both against a real file and the real backend: the schema of
 * the *released* application is planted in the file (the exported schemas are unchanged
 * by the scheduler, so this is the file the released build wrote), the scheduler writes
 * its tables into it, and the application opens the file again and reads its own data.
 *
 * The one thing that cannot be proved here is the *old binary* itself: no released
 * desktop build is executed by this test, and Room refuses a file whose identity hash
 * is not its own — a rule of Room's that any schema change of the application carries,
 * scheduler or not. What is proved is the part this change is responsible for: the
 * scheduler adds tables and changes nothing else.
 */
@Tag("slow")
@Tag("slow:data")
class DesktopSchedulerDatabaseCompatibilityTest {
    private val clock = FakeClock(Instant.parse("2026-03-01T00:00:00Z"))
    private val fixtures = mutableListOf<DatabaseTestFixture>()
    private val scopes = mutableListOf<CoroutineScope>()
    private val schedulers = mutableListOf<KmpWorkManagerBackgroundWorkScheduler>()
    private val reported = mutableListOf<Pair<Throwable, String>>()

    private val crashReporter =
        object : CrashReportingPort {
            override fun report(
                error: Throwable,
                issueKey: String,
            ) {
                reported += error to issueKey
            }

            override fun addBreadcrumb(message: String) = Unit
        }

    @AfterEach
    fun tearDown() =
        runBlocking {
            schedulers.forEach { scheduler ->
                runCatching { scheduler.close() }.onFailure { failure ->
                    Logger.withTag("scheduler-compatibility-test").e(failure) { "the scheduler did not close cleanly" }
                }
            }
            schedulers.clear()
            scopes.forEach { it.cancel() }
            scopes.clear()
            fixtures.forEach { it.close() }
            fixtures.clear()
            reported.clear()
        }

    /**
     * The scheduler's tables do not disturb the application's schema or its data.
     *
     * The file is the one the released desktop build wrote: the application's own
     * tables, no scheduler table. The scheduler opens it and writes its tables into it,
     * and afterwards the file is still the application's file — the same version, the
     * same identity hash, the same rows — and the application opens it again and reads
     * its own data through its own connection.
     */
    @Test
    fun theSchedulerTablesDoNotDisturbTheApplicationSchemaOrItsData() =
        runBlocking {
            val fixture = newFixture()

            // The file of the released build: the application's own tables, nothing else.
            plantSchema(fixture, SCHEMA_VERSION)

            // The application opens it: the first access validates the identity hash of
            // the file.
            val database = fixture.database()
            val identity = identityHashOfFile(fixture)
            assertEquals(
                SCHEMA_VERSION.toLong(),
                userVersionOfFile(fixture),
                "the file is not the schema of the release",
            )
            writeApplicationRow(database)
            database.close()

            // The scheduler opens the same file and writes its own tables into it.
            val scheduler = scheduler(fixture.reopen())
            scheduler.schedule(JOB_ID, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()

            // The tables of the scheduler are in the file...
            val tables = schedulerTablesOfFile(fixture)
            assertTrue(tables.isNotEmpty(), "the scheduler wrote no table of its own")
            assertTrue(
                tables.containsAll(listOf("kmp_scheduler_task", "kmp_work_schema")),
                "the scheduler did not write the tables of the release: $tables",
            )

            // ...and the schema of the application is where it was.
            assertEquals(
                identity,
                identityHashOfFile(fixture),
                "the scheduler changed the identity hash of the application",
            )
            assertEquals(
                SCHEMA_VERSION.toLong(),
                userVersionOfFile(fixture),
                "the scheduler changed the version of the application",
            )
            assertEquals(1, applicationRowsOfFile(fixture), "the scheduler disturbed the rows of the application")

            // And the application opens the file again: the extra tables are not its
            // own, and it does not mind them.
            val reopened = fixture.reopen()
            assertEquals(1, applicationRowsOf(reopened), "the application does not read its own data any more")
        }

    /**
     * The scheduler's tables survive the application's own migration.
     *
     * The file is one of an older release: the application opens it and runs its own
     * migration — the chain is the application's, and the scheduler is not part of it.
     * The scheduler then writes its tables into the migrated file, and the application
     * opens the file again: the migration is the application's own, and the scheduler's
     * tables are not in the way of it.
     */
    @Test
    fun theSchedulerTablesSurviveTheMigrationOfAnOlderSchema() =
        runBlocking {
            val fixture = newFixture()
            val older = SCHEMA_VERSION - 1

            // The file of an older release.
            plantSchema(fixture, older)

            // The application opens it and migrates it: the version of the file is the
            // version of the application afterwards, and the scheduler is not part of
            // that chain.
            val database = fixture.database()
            // The first access is what opens the file — and what runs the migration.
            writeApplicationRow(database)
            assertEquals(
                SCHEMA_VERSION.toLong(),
                userVersionOfFile(fixture),
                "the application did not migrate the file",
            )
            database.close()

            // The scheduler writes its tables into the migrated file.
            val scheduler = scheduler(fixture.reopen())
            scheduler.schedule(JOB_ID, JobSchedule.Periodic(HOUR))
            scheduler.awaitIdle()
            assertTrue(schedulerTablesOfFile(fixture).isNotEmpty(), "the scheduler wrote no table of its own")

            // And the application opens the file once more: the migration is not needed
            // any more, the data is where it was, and the extra tables are ignored.
            val reopened = fixture.reopen()
            assertEquals(
                SCHEMA_VERSION.toLong(),
                userVersionOfFile(fixture),
                "the scheduler changed the version of the application",
            )
            assertEquals(1, applicationRowsOf(reopened), "the scheduler disturbed the rows of the application")
        }

    // ─── The world the tests run in ──────────────────────────────────────────

    private fun newFixture(): DatabaseTestFixture = DatabaseTestFixture.onDisk().also { fixtures += it }

    /** Plants the exported schema of [version] into the file of the fixture. */
    private fun plantSchema(
        fixture: DatabaseTestFixture,
        version: Int,
    ) {
        fixture.connect().use { connection ->
            applyExportedSchema(version, connection)
        }
    }

    @Suppress("InjectDispatcher") // the backend runs its engine on real threads; a test dispatcher would not be it
    private fun scheduler(database: AppDatabase): KmpWorkManagerBackgroundWorkScheduler {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        return KmpWorkManagerBackgroundWorkScheduler(
            catalog = ListBackgroundJobCatalog(listOf(NoopJob(JOB_ID))),
            database = database,
            clock = clock,
            scope = scope,
            crashReporter = crashReporter,
            zone = TimeZone.UTC,
        ).also { schedulers += it }
    }

    /** A job that does nothing: the file is what is under test, not the work. */
    private class NoopJob(override val id: String) : BackgroundJob {
        override val requiresNetwork: Boolean = false

        override suspend fun run(): JobOutcome = JobOutcome.Success
    }

    // ─── Reading the file ────────────────────────────────────────────────────

    /** The identity hash the application wrote into the file. */
    private fun identityHashOfFile(fixture: DatabaseTestFixture): String? =
        fixture.connect().use { connection ->
            connection
                .prepare("SELECT identity_hash FROM room_master_table WHERE id = 42")
                .use { statement ->
                    if (statement.step()) statement.getText(0) else null
                }
        }

    /** The version the application wrote into the file. */
    private fun userVersionOfFile(fixture: DatabaseTestFixture): Long =
        fixture.connect().use { connection ->
            connection.prepare("PRAGMA user_version").use { statement ->
                statement.step()
                statement.getLong(0)
            }
        }

    /** The tables the scheduler wrote into the file. */
    private fun schedulerTablesOfFile(fixture: DatabaseTestFixture): List<String> =
        fixture.connect().use { connection ->
            connection
                .prepare("SELECT name FROM sqlite_master WHERE type = 'table' AND name LIKE 'kmp_%'")
                .use { statement ->
                    buildList {
                        while (statement.step()) add(statement.getText(0))
                    }
                }
        }

    /** The rows of the application, read from the file itself. */
    private fun applicationRowsOfFile(fixture: DatabaseTestFixture): Int =
        fixture.connect().use { connection ->
            connection.prepare("SELECT tag_id FROM task_tags").use { statement ->
                var count = 0
                while (statement.step()) count++
                count
            }
        }

    /** The rows of the application, read through the application's own connection. */
    private suspend fun applicationRowsOf(database: AppDatabase): Int =
        database.useConnection(isReadOnly = true) { connection ->
            connection.usePrepared("SELECT tag_id FROM task_tags") { statement ->
                var count = 0
                while (statement.step()) count++
                count
            }
        }

    /** Writes a row of the application itself. */
    private suspend fun writeApplicationRow(database: AppDatabase) {
        database.taskDao().upsertTagCrossRef(TaskTagCrossRef(TASK_ID, TAG_ID))
    }

    private companion object {
        /** The job the scheduler is asked to run. */
        const val JOB_ID: String = "compat-job"

        /** The task of the row the application writes. */
        const val TASK_ID: String = "task-1"

        /** The tag of the row the application writes. */
        const val TAG_ID: String = "tag-1"

        /** The interval of the schedule the scheduler is asked to arm. */
        val HOUR: Duration = Duration.parse("1h")
    }
}
