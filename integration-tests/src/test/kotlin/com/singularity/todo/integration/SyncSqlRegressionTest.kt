package com.singularity.todo.integration

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestFactory
import org.testcontainers.utility.MountableFile
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals

@Tag("sync-sql")
@SupabaseIntegrationTest
class SyncSqlRegressionTest {
    @TestFactory
    fun `all sync SQL scenarios run against Supabase`(environment: SupabaseEnvironment): List<DynamicTest> =
        syncSqlScripts().map { script ->
            DynamicTest.dynamicTest(script.fileName.toString()) { runSyncSqlScript(environment, script) }
        }
}

internal fun syncSqlScripts(): List<Path> {
    val root = Migrations.repositoryRoot
    val regressionDirectory = root.resolve("infra/supabase/tests")
    val scripts =
        Files.list(regressionDirectory).use { paths ->
            paths.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".sql") }.sorted().toList()
        }
    check(scripts.isNotEmpty()) { "No SQL regression scenarios found in $regressionDirectory" }
    return listOf(root.resolve("docs/sync-server-integration-test.sql")) + scripts
}

internal fun runSyncSqlScript(
    environment: SupabaseEnvironment,
    script: Path,
) {
    val postgres = environment.container as SupabasePostgres
    val file = script.fileName.toString()
    if (file == LEGACY_PROFILE_MIGRATION || file == DOCUMENT_REVISION_UPGRADE) {
        // Each upgrade case seeds rows using the previous schema and RPCs.
        SupabaseEnvironment().use { legacy ->
            val legacyPostgres = SupabasePostgres(password = postgres.password, jwtSecret = postgres.jwtSecret)
            legacy.container = legacyPostgres
            legacy.start()
            if (file == DOCUMENT_REVISION_UPGRADE) {
                val revisionMigration = Migrations.fileNamed("2026-12-29-sync-document-revisions.sql")
                legacy.applyChain(Migrations.files.takeWhile { it != revisionMigration })
            }
            runScript(legacyPostgres, script, migrated = false)
        }
    } else {
        val extensions = "select string_agg(extname, ',' order by extname) from pg_extension"
        val installed = environment.database.scalar(extensions)
        runScript(postgres, script, migrated = true)
        assertEquals(
            installed,
            environment.database.scalar(extensions),
            "${script.fileName} changed installed extensions",
        )
    }
}

private fun runScript(
    postgres: SupabasePostgres,
    script: Path,
    migrated: Boolean,
) {
    val remote = "/tmp/sync-sql"
    val destination = "$remote/${script.fileName}"
    val prepared = postgres.execInContainer("mkdir", "-p", "$remote/infra/supabase/migrations")
    assertEquals(0, prepared.exitCode, prepared.stderr)
    postgres.copyFileToContainer(MountableFile.forHostPath(script), destination)
    if (!migrated) {
        Migrations.files.forEach { migration ->
            postgres.copyFileToContainer(
                MountableFile.forHostPath(migration),
                "$remote/${Migrations.repositoryRoot.relativize(migration)}",
            )
        }
    }
    val result =
        postgres.execInContainer(
            "sh",
            "-ec",
            "cd /tmp/sync-sql; export PGPASSWORD=\$POSTGRES_PASSWORD; " +
                "export PGOPTIONS='-c statement_timeout=60s -c lock_timeout=20s'; " +
                "exec psql -X -U supabase_admin -d postgres -v ON_ERROR_STOP=1 " +
                "-v \"dblink_connstr=host=/var/run/postgresql dbname=postgres user=supabase_admin " +
                "password=\$POSTGRES_PASSWORD\" \"\$@\"",
            "sync-sql",
            if (migrated) "-vmigrated=1" else "-vstandalone=1",
            "-f",
            destination,
        )
    val output = "${result.stdout}\n${result.stderr}".replace(postgres.password, "[redacted]")
    assertEquals(0, result.exitCode, "${script.fileName}\n$output")
}

private const val LEGACY_PROFILE_MIGRATION = "2026-12-16-profile-migration-regression.sql"
private const val DOCUMENT_REVISION_UPGRADE = "2026-12-29-sync-document-revision-upgrade.sql"
