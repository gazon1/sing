package com.singularity.todo.integration

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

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
 *
 * ## The temporary directories
 *
 * The CLI reads the migrations from a work directory the fixture builds. The
 * fixture OWNS those directories: it creates them, it removes them when the
 * work is done, and it removes the ones a failed run left behind when it is
 * closed. `deleteOnExit` does none of that — it deletes a file when the JVM
 * exits, it does not remove a directory that holds anything, and it runs at
 * the end of the JVM rather than at the end of the work, so every run of the
 * suite left its work directories behind.
 *
 * The work directories live under a root the fixture makes, and the fixture
 * owns that root too: it is removed with the same recursive walk when the
 * fixture is closed.
 *
 * JUnit's `@TempDir` does not fit here, and the reason is the lifecycle of
 * these tests: they are `@TestInstance(PER_CLASS)` and the chain is
 * installed in `@BeforeAll`, and JUnit injects a `@TempDir` field AFTER
 * `@BeforeAll` has run. A directory that does not exist yet cannot hold the
 * work of a `@BeforeAll` method. The tests that need a temporary directory
 * of their own DO use `@TempDir` — a test that owns its whole lifecycle can
 * have one.
 */
class PostgresFixture(private val addPublicBucketColumn: Boolean = false) : AutoCloseable {
    private val container = SupabasePostgres()

    /** Whether the container was started, and therefore has to be stopped. */
    private var started = false

    /** The roots this fixture created, and therefore has to remove. */
    private val ownedRoots = mutableListOf<Path>()

    /** The work directories that are still there. */
    private val workDirectories = mutableListOf<Path>()

    lateinit var database: Database
        private set

    lateinit var cli: SupabaseCli
        private set

    /** Starts the container and waits until the database answers. */
    fun start() {
        container.start()
        started = true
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

    /**
     * A fresh work directory for the CLI, holding every migration — and the
     * removal of it when the work is done.
     *
     * The removal is in a `finally`, so it happens whether the CLI call
     * succeeded, failed, or the assertion after it failed. A directory that
     * outlives the work it was made for is a directory nobody looks after.
     */
    fun <T> withWorkDirectory(block: (Path) -> T): T {
        val root = newWorkDirectory()
        return try {
            Migrations.writeWorkDirectory(root)
            block(root)
        } finally {
            remove(root)
        }
    }

    /**
     * A fresh work directory in which the sync file is the file as it was
     * before the repair — the repository's file with the grant naming the
     * two-argument signature.
     */
    fun <T> withWorkDirectoryWithPreviousSyncFile(block: (Path) -> T): T {
        val root = newWorkDirectory()
        return try {
            val sync = Migrations.fileNamed(Migrations.SYNC_SCHEMA)
            Migrations.writeWorkDirectoryWith(
                root,
                Migrations.files,
                mapOf(sync to Migrations.previousSyncSchemaContent()),
            )
            block(root)
        } finally {
            remove(root)
        }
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
        withWorkDirectory { root -> cli.repairReverted(cliUrl, root, version) }
        withWorkDirectory { root -> cli.migrationUp(cliUrl, root) }
    }

    override fun close() {
        // The work directories are removed when the work is done; this is the
        // backstop for the ones a run that died left behind.
        workDirectories.toList().forEach { remove(it) }
        ownedRoots.toList().forEach { deleteRecursively(it) }
        // A container that was never started has nothing to stop.
        if (started) {
            container.stop()
        }
    }

    /** The directory the work directories live in. */
    private val root: Path by lazy {
        Files.createTempDirectory("supabase-migrations").also { ownedRoots.add(it) }
    }

    /** A fresh work directory, owned by this fixture. */
    private fun newWorkDirectory(): Path {
        val directory = Files.createTempDirectory(root, "migrations-")
        workDirectories.add(directory)
        return directory
    }

    /** Removes a work directory and everything in it. */
    private fun remove(directory: Path) {
        workDirectories.remove(directory)
        deleteRecursively(directory)
    }

    /**
     * Removes a directory and everything in it.
     *
     * The walk does NOT follow symbolic links, so the link the CLI reads a
     * migration through is removed as a link: the repository's own file,
     * which the link points at, is not touched. Deleting the target instead
     * would take a migration out of the repository because a test made a
     * temporary directory.
     *
     * The children go before their parents, and a failure to delete is not
     * raised: the directory is a temporary artefact, and an error about
     * deleting it would replace the error the test is actually about.
     */
    private fun deleteRecursively(directory: Path) {
        try {
            val entries = mutableListOf<Path>()
            Files.walk(directory).use { walk -> walk.forEach { entry -> entries.add(entry) } }
            entries
                .sortedByDescending { it.nameCount }
                .forEach { entry -> runCatching { Files.deleteIfExists(entry) } }
        } catch (ignored: Exception) {
            // The directory is gone already, or it cannot be walked. Either
            // way, the failure that matters is the test's own.
        }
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
