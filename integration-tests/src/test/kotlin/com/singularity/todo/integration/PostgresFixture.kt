package com.singularity.todo.integration

import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createTempDirectory

/**
 * The environment a migration is applied to: a PostgreSQL container, a
 * connection to it, and the CLI that applies the migrations.
 *
 * The container is the Supabase image the project pins, so the database has
 * the schemas the migrations need — `auth`, `storage`, `auth.uid()` — and
 * not a plain PostgreSQL that would fail on the first foreign key.
 *
 * The fixture is closed by the test that owns it, and closing it stops the
 * container: a failed test leaves nothing running, which is the difference
 * between a suite that can be re-run and one that cannot.
 */
class PostgresFixture(private val addPublicBucketColumn: Boolean = false) : AutoCloseable {
    private val container = SupabasePostgres()

    lateinit var database: Database
        private set

    lateinit var cli: SupabaseCli
        private set

    /** Starts the container and waits until the database answers. */
    fun start() {
        container.start()
        database = Database(container.jdbcUrl())
        cli =
            SupabaseCli(
                Path.of(
                    System.getProperty("supabase.cli.path")
                        ?: error(
                            "supabase.cli.path is not set — the test task declares it; see " +
                                "integration-tests/build.gradle.kts",
                        ),
                ),
            )
        awaitDatabase()
        if (addPublicBucketColumn) {
            addPublicBucketColumn()
        }
    }

    /**
     * Gives `storage.buckets` the `public` column the newer Supabase images
     * carry.
     *
     * The image this repository pins (`supabase/postgres:15.8.1.085`) predates
     * the column, and the migration has a branch for an image that HAS it. A
     * branch that is never executed is a branch nobody knows works, so the
     * column is added here — as the role that owns the table, because `alter
     * table` refuses every other role, `postgres` included.
     *
     * This is a simulation of the newer schema and not the newer schema: it
     * adds the column and nothing else. The migration's branch reads the
     * column's existence and writes it, and both are exercised against a real
     * column of the real type.
     */
    private fun addPublicBucketColumn() {
        val owner =
            Database(
                container.jdbcUrlAsSuperuser(),
                SupabasePostgres.SUPERUSER,
                SupabasePostgres.PASSWORD,
            )
        owner.execute("alter table storage.buckets add column if not exists public boolean")
    }

    /** The URL the CLI takes. */
    val cliUrl: String
        get() = container.cliUrl()

    /** A fresh work directory for the CLI, holding every migration. */
    fun workDirectory(): Path {
        val root = createTempDirectory("supabase-migrations")
        root.toFile().deleteOnExit()
        Migrations.writeWorkDirectory(root)
        return root
    }

    /**
     * A fresh work directory in which the sync file is the file as it was
     * before the repair — the repository's file with the grant naming the
     * two-argument signature.
     */
    fun workDirectoryWithPreviousSyncFile(): Path {
        val root = createTempDirectory("supabase-migrations")
        root.toFile().deleteOnExit()
        val sync = Migrations.fileNamed(Migrations.SYNC_SCHEMA)
        Migrations.writeWorkDirectoryWith(
            root,
            Migrations.files,
            mapOf(sync to Migrations.previousSyncSchemaContent()),
        )
        return root
    }

    /**
     * Applies one migration file again, with the CLI.
     *
     * The CLI applies a file that the history table does not know about, so
     * the file is first taken OUT of the history — `migration repair
     * --status reverted` — and then applied again by `migration up`. Both are
     * the CLI's own commands: this is the way a repaired file reaches a
     * database that has already seen it.
     */
    fun reapply(fileName: String) {
        val version = Migrations.versionOf(Migrations.fileNamed(fileName))
        cli.repairReverted(cliUrl, workDirectory(), version)
        cli.migrationUp(cliUrl, workDirectory())
    }

    override fun close() {
        container.stop()
    }

    private fun awaitDatabase() {
        // The image initialises itself before it answers: it creates the
        // roles, the schemas and the extensions, and on a cold machine that
        // takes minutes. The wait is generous on purpose — a slow start is
        // not a failure, and a failure that only shows up as a timeout is a
        // failure nobody can act on.
        val deadline = System.nanoTime() + Duration.ofMinutes(3).toNanos()
        var lastFailure: Exception? = null
        while (System.nanoTime() < deadline) {
            try {
                database.connect().use { it.isValid(2) }
                if (theImageHasFinishedInitialising()) {
                    return
                }
            } catch (failure: Exception) {
                lastFailure = failure
                if (!container.isRunning) {
                    // The container died — the image's own init failed, and
                    // its log says why. Without the log the failure reads as
                    // "connection refused", which names no cause at all.
                    error(
                        "the PostgreSQL container stopped before it answered:\n" +
                            container.diagnostics +
                            "\n" +
                            failure.stackTraceToString(),
                    )
                }
                Thread.sleep(500)
            }
        }
        error(
            "the PostgreSQL container did not become ready within three minutes" +
                lastFailure?.let { ": $it" }.orEmpty(),
        )
    }

    /**
     * Has the image finished initialising itself?
     *
     * The image starts a database, creates the roles and the schemas, and
     * only then restarts for real — and a database that answers a query in
     * the middle of that is a database whose schemas are not there yet. The
     * symptom is an error that names a table the image is about to create,
     * which reads as a broken migration and is not.
     *
     * The marker is the LAST thing the image's init scripts create: the event
     * trigger function of the post-setup script. When it exists, the auth
     * schema, the storage schema and the roles are all in place.
     */
    private fun theImageHasFinishedInitialising(): Boolean {
        val ready =
            database.scalar(
                """
                select
                    to_regclass('storage.buckets') is not null
                    and to_regprocedure('auth.uid()') is not null
                    and to_regprocedure('extensions.grant_pg_cron_access()') is not null
                """.trimIndent(),
            )
        return ready == "t"
    }
}
