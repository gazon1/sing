package com.singularity.todo.integration

import org.testcontainers.containers.Network
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/** Owns one initialized PostgreSQL and its private Docker network. */
class SupabaseEnvironment private constructor(
    private val network: Network,
    private val postgres: SupabasePostgres,
    val database: Database,
    private val cli: SupabaseCli,
) : AutoCloseable {
    fun appliedMigrationVersions(): List<String?> =
        database.rows("select version from supabase_migrations.schema_migrations order by version").map { it.first() }

    private fun applyChain(files: List<Path>) {
        withMigrationDirectory(files) { cli.reset(postgres.cliUrl(), it) }
        val expected = files.map(Migrations::versionOf)
        val applied = appliedMigrationVersions()
        check(applied == expected) { "Expected migration chain $expected, applied $applied" }
    }

    fun applyPreviousSyncSchema(): CliResult =
        withMigrationDirectory(
            changed =
                mapOf(Migrations.fileNamed(Migrations.SYNC_SCHEMA) to Migrations.previousSyncSchemaContent()),
        ) {
            cli.migrationUpAllowingFailure(postgres.cliUrl(), it)
        }

    fun applyPendingMigrations() {
        withMigrationDirectory { cli.migrationUp(postgres.cliUrl(), it) }
    }

    fun reapply(fileName: String) {
        val version = Migrations.versionOf(Migrations.fileNamed(fileName))
        withMigrationDirectory { root ->
            cli.repairReverted(postgres.cliUrl(), root, version)
            cli.migrationUp(postgres.cliUrl(), root)
        }
    }

    internal fun startService(
        service: SyncService,
        role: String,
    ) {
        // The role comes from the two service definitions and the password is a fixture UUID.
        try {
            val admin = Database(postgres, SupabasePostgres.SUPERUSER)
            admin.execute("alter role $role password '${postgres.password}'")
        } catch (failure: SQLException) {
            throw IllegalStateException(
                "Could not configure Supabase role $role",
                postgres.redactor.diagnostic(failure),
            )
        }
        service.withNetwork(network).startSafely(postgres.redactor)
    }

    internal fun serviceUrl(role: String): String = postgres.serviceUrl(role)

    internal val jwtSecret: String get() = postgres.jwtSecret

    internal fun executeSql(
        script: Path,
        currentSchema: Boolean,
    ) = postgres.executeSql(script, currentSchema)

    override fun close() {
        network.use { postgres.close() }
    }

    companion object {
        internal fun start(
            migrations: List<Path> = Migrations.files,
            addPublicBucketColumn: Boolean = false,
            postgres: SupabasePostgres = SupabasePostgres(),
        ): SupabaseEnvironment =
            Network.newNetwork().closeOnFailure { network ->
                postgres.closeOnFailure { container ->
                    container.withNetwork(network).withNetworkAliases(SupabasePostgres.ALIAS)
                    container.startSafely(container.redactor)
                    val database = Database(container)
                    database.connect().use { check(it.isValid(2)) { "Supabase PostgreSQL did not answer JDBC" } }
                    if (addPublicBucketColumn) {
                        Database(container, SupabasePostgres.SUPERUSER)
                            .execute("alter table storage.buckets add column if not exists public boolean")
                    }
                    val cli =
                        SupabaseCli(
                            Path.of(checkNotNull(System.getProperty("supabase.cli.path"))),
                            secrets = container.redactor,
                        )
                    SupabaseEnvironment(network, container, database, cli).also {
                        if (migrations.isNotEmpty()) it.applyChain(migrations)
                    }
                }
            }
    }
}

@OptIn(ExperimentalPathApi::class)
internal fun <T> withMigrationDirectory(
    files: List<Path> = Migrations.files,
    changed: Map<Path, String> = emptyMap(),
    block: (Path) -> T,
): T {
    val root = Files.createTempDirectory("supabase-migrations-")
    return AutoCloseable { root.deleteRecursively() }.use {
        Migrations.writeWorkDirectory(root, files, changed)
        block(root)
    }
}

/** Transfer ownership on success. On failure use the same suppression rules as normal teardown. */
internal inline fun <R : AutoCloseable, T> R.closeOnFailure(block: (R) -> T): T =
    try {
        block(this)
    } catch (failure: Throwable) {
        use { throw failure }
    }
