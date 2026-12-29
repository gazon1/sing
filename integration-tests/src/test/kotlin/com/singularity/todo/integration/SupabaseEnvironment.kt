package com.singularity.todo.integration

import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import java.time.Duration

/**
 * The environment a migration is applied to: a PostgreSQL container, a
 * connection to it, and the CLI that applies the migrations.
 *
 * The container is the Supabase image the project pins, so the database has
 * the schemas the migrations need — `auth`, `storage`, `auth.uid()` — and
 * not a plain PostgreSQL that would fail on the first foreign key.
 *
 * The environment is made by [SupabaseExtension] and closed by it, and
 * closing it stops the container: a failed test leaves nothing running, which
 * is the difference between a suite that can be re-run and one that cannot.
 *
 * ## The temporary directories
 *
 * The CLI reads the migrations from a work directory the environment builds. The
 * environment OWNS those directories: it creates them, it removes them when the
 * work is done, and it removes the ones a failed run left behind when it is
 * closed. `deleteOnExit` does none of that — it deletes a file when the JVM
 * exits, it does not remove a directory that holds anything, and it runs at
 * the end of the JVM rather than at the end of the work, so every run of the
 * suite left its work directories behind.
 *
 * The work directories live under a root the environment makes, and the environment
 * owns that root too: it is removed with the same recursive walk when the
 * environment is closed.
 *
 * JUnit's `@TempDir` does not fit here, and the reason is the lifecycle of
 * these tests: the chain is installed before the class runs, and JUnit
 * injects a `@TempDir` field AFTER that phase. A directory that does not
 * exist yet cannot hold the work of the before-all phase. The tests that
 * need a temporary directory of their own DO use `@TempDir` — a test that
 * owns its whole lifecycle can have one.
 */
class SupabaseEnvironment(private val addPublicBucketColumn: Boolean = false) : AutoCloseable {
    private var containerOrNull: PostgresContainer? = null

    /** Whether the environment has already been closed. */
    private var closed = false

    /**
     * Whether the environment has been closed.
     *
     * It is visible to the tests of this module because the test that watches
     * the LIFECYCLE of the environment needs to see that the extension closed
     * it — the container of a closed environment is stopped, and that is the
     * only thing the lifecycle has to be judged by.
     */
    internal val isClosed: Boolean
        get() = closed

    /**
     * The container the environment owns.
     *
     * A test that is about the CLEANUP of the environment replaces it with a
     * fake. The cleanup of a temporary directory has to be able to fail, and
     * a test cannot make a removal fail on demand — and it cannot ask a
     * Docker daemon to fail on demand either.
     *
     * The container is made when it is first asked for, so that a test that
     * never touches the database never talks to Docker.
     */
    internal var container: PostgresContainer
        get() = containerOrNull ?: SupabasePostgres().also { containerOrNull = it }
        set(value) {
            containerOrNull = value
        }

    /** Whether the container was started, and therefore has to be stopped. */
    internal var started = false

    /**
     * How a directory the environment owns is removed.
     *
     * The seam for the same reason as the container: a test has to be able
     * to make the removal FAIL, to see that the container is stopped anyway
     * and that the failure is reported rather than swallowed.
     */
    internal var removeDirectory: (Path) -> Unit = { deleteRecursively(it) }

    /** The roots this environment created, and therefore has to remove. */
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
        database = Database(container)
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
        val owner = Database(container, SupabasePostgres.SUPERUSER)
        owner.execute("alter table storage.buckets add column if not exists public boolean")
    }

    /** The URL the CLI takes. */
    val cliUrl: String
        get() = container.cliUrl()

    /**
     * Applies the whole chain, with the CLI, to the database.
     *
     * This is the clean install: the CLI drops what the migrations own and
     * applies every file of the repository again. It is a separate step
     * because a test may want a database WITHOUT the chain — the test that
     * applies the broken file itself needs exactly that.
     */
    fun applyChain(files: List<Path> = Migrations.files) {
        withWorkDirectory(files) { root -> cli.reset(cliUrl, root) }
    }

    fun appliedMigrationVersions(): List<String?> =
        database.rows("select version from supabase_migrations.schema_migrations order by version").map { it.first() }

    /**
     * A fresh work directory for the CLI, holding every migration — and the
     * removal of it when the work is done.
     *
     * The removal is in a `finally`, so it happens whether the CLI call
     * succeeded, failed, or the assertion after it failed. A directory that
     * outlives the work it was made for is a directory nobody looks after.
     */
    fun <T> withWorkDirectory(
        files: List<Path> = Migrations.files,
        block: (Path) -> T,
    ): T =
        withOwnedDirectory { root ->
            Migrations.writeWorkDirectory(root, files)
            block(root)
        }

    /**
     * A fresh work directory in which the sync file is the file as it was
     * before the repair — the repository's file with the grant naming the
     * two-argument signature.
     */
    fun <T> withWorkDirectoryWithPreviousSyncFile(block: (Path) -> T): T =
        withOwnedDirectory { root ->
            val sync = Migrations.fileNamed(Migrations.SYNC_SCHEMA)
            Migrations.writeWorkDirectoryWith(
                root,
                Migrations.files,
                mapOf(sync to Migrations.previousSyncSchemaContent()),
            )
            block(root)
        }

    /**
     * A fresh work directory, the work in it, and the removal of it —
     * whatever the work did.
     *
     * The removal happens whether the work succeeded or failed, and a failure
     * of the removal does not replace the failure of the work: it is attached
     * to it, so the test's own failure is the one that is reported.
     */
    private fun <T> withOwnedDirectory(work: (Path) -> T): T {
        val root = newWorkDirectory()
        var cleanupFailure: Throwable? = null
        val outcome: Result<T> =
            try {
                Result.success(work(root))
            } catch (thrown: Throwable) {
                Result.failure(thrown)
            } finally {
                cleanupFailure = runCatching { remove(root) }.exceptionOrNull()
            }
        val failure = outcome.exceptionOrNull()
        if (failure != null) {
            cleanupFailure?.let { failure.addSuppressed(it) }
            throw failure
        }
        cleanupFailure?.let { throw it }
        return outcome.getOrThrow()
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
        // Closing twice is closing once: the extension closes the
        // environment when the class is over AND the store that holds it
        // closes it again on the way out. A second cleanup would remove a
        // directory that is not there any more and would stop a container
        // that is already stopped — the second close reports both as
        // failures that nobody can act on.
        if (closed) {
            return
        }
        closed = true

        val failures = mutableListOf<Throwable>()

        // The work directories are removed when the work is done; this is the
        // backstop for the ones a run that died left behind.
        //
        // Every directory is attempted, and a failure to remove one of them
        // does not stop the removal of the others: the directory that cannot
        // be removed is one directory, and the rest are still there.
        workDirectories.toList().forEach { directory ->
            // The directory is taken off the list BEFORE it is removed. A
            // directory that is removed twice is a directory that a run that
            // does not own it can remove.
            workDirectories.remove(directory)
            collect(failures) { removeDirectory(directory) }
        }
        ownedRoots.toList().forEach { root ->
            ownedRoots.remove(root)
            collect(failures) { removeDirectory(root) }
        }

        // The container is stopped even when the removal of a directory
        // failed. A container that outlives the environment outlives the test —
        // it keeps its port, its memory and its image layer — and a
        // temporary directory that cannot be removed has no say in that.
        // A container that was never started has nothing to stop.
        if (started) {
            collect(failures) { container.stop() }
        }

        // The first failure is the one that is reported, and the others are
        // attached to it: nothing is lost, and nothing is masked.
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach { first.addSuppressed(it) }
            throw first
        }
    }

    /** Runs a step of the cleanup and keeps its failure, if it has one. */
    private fun collect(
        failures: MutableList<Throwable>,
        step: () -> Unit,
    ) {
        runCatching(step).exceptionOrNull()?.let { failures.add(it) }
    }

    /** The directory the work directories live in. */
    private val root: Path by lazy {
        Files.createTempDirectory("supabase-migrations").also { ownedRoots.add(it) }
    }

    /**
     * A fresh work directory, owned by this environment.
     *
     * It is visible to the tests of this module because a test about the
     * cleanup of the environment needs a directory the environment still owns — a
     * directory that is still on the environment's list when the environment is
     * closed.
     */
    internal fun newWorkDirectory(): Path {
        val directory = Files.createTempDirectory(root, "migrations-")
        workDirectories.add(directory)
        return directory
    }

    /** Removes a work directory and everything in it. */
    private fun remove(directory: Path) {
        workDirectories.remove(directory)
        removeDirectory(directory)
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
     * The children go before their parents, and every child is attempted: a
     * failure to delete one of them does not stop the deletion of the rest.
     * A failure of the deletion is reported — the directory is a temporary
     * artefact, but a directory that could not be removed is a directory
     * that is still there, and the caller has to learn about it.
     */
    internal fun deleteRecursively(directory: Path) {
        if (!Files.isDirectory(directory)) {
            // There is nothing to walk: the directory is gone already, or it
            // was never a directory. There is nothing to remove, and there
            // is nothing to report.
            return
        }
        val entries = mutableListOf<Path>()
        Files.walk(directory).use { walk -> walk.forEach { entry -> entries.add(entry) } }
        val failures = mutableListOf<Throwable>()
        entries
            .sortedByDescending { it.nameCount }
            .forEach { entry ->
                runCatching { Files.deleteIfExists(entry) }
                    .exceptionOrNull()
                    ?.let { failures.add(it) }
            }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach { first.addSuppressed(it) }
            throw first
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
                val terminalFailure =
                    when {
                        failure is SQLException && failure.sqlState == "28P01" -> {
                            failure
                        }

                        !container.isAlive() -> {
                            IllegalStateException(
                                "the PostgreSQL container stopped before it answered:\n" + container.diagnostics(),
                                failure,
                            )
                        }

                        else -> {
                            null
                        }
                    }
                if (terminalFailure != null) throw terminalFailure
                lastFailure = failure
                Thread.sleep(500)
            }
        }
        throw IllegalStateException(
            "the PostgreSQL container did not become ready within three minutes",
            lastFailure,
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
