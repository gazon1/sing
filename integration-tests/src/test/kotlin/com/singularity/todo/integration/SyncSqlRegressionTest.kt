package com.singularity.todo.integration

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.junit.jupiter.api.parallel.ResourceLock
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals

@SyncDatabaseTest
@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock(SYNC_SCHEMA_RESOURCE)
internal class SyncSqlRegressionTest {
    @TestFactory
    fun `sync SQL regressions`(environment: SyncDatabaseEnvironment): List<DynamicTest> =
        scenarios(Migrations.repositoryRoot).map { scenario ->
            DynamicTest.dynamicTest(scenario.script.fileName.toString()) {
                when (val state = scenario.initialState) {
                    InitialState.Current -> {
                        environment.executeSql(scenario.script)
                    }

                    InitialState.Clean -> {
                        SupabaseEnvironment
                            .start(
                                emptyList(),
                            ).use { it.executeSql(scenario.script, currentSchema = false) }
                    }

                    is InitialState.Before -> {
                        val migration = Migrations.fileNamed(state.migration)
                        SupabaseEnvironment.start(Migrations.files.takeWhile { it != migration }).use {
                            it.executeSql(scenario.script, currentSchema = false)
                        }
                    }
                }
            }
        }
}

private data class MigrationScenario(val script: Path, val initialState: InitialState)

private sealed interface InitialState {
    data object Current : InitialState

    data object Clean : InitialState

    data class Before(val migration: String) : InitialState
}

private fun scenarios(root: Path): List<MigrationScenario> {
    val directory = root.resolve("infra/supabase/tests")
    val current = sqlFiles(directory)
    check(current.isNotEmpty()) { "No current-schema SQL regressions in $directory" }
    val upgrades = directory.resolve("upgrades")
    val upgradeCases =
        listOf(
            MigrationScenario(upgrades.resolve("2026-12-16-profile-migration-regression.sql"), InitialState.Clean),
            MigrationScenario(
                upgrades.resolve("2026-12-29-sync-document-revision-upgrade.sql"),
                InitialState.Before("2026-12-29-sync-document-revisions.sql"),
            ),
        )
    assertEquals(
        upgradeCases
            .map {
                it.script
            }.sorted(),
        sqlFiles(upgrades),
        "Each upgrade script needs an explicit initial schema",
    )
    return listOf(MigrationScenario(root.resolve("docs/sync-server-integration-test.sql"), InitialState.Current)) +
        (current.map { MigrationScenario(it, InitialState.Current) } + upgradeCases).sortedBy { it.script.fileName }
}

private fun sqlFiles(directory: Path): List<Path> =
    Files.list(directory).use { paths ->
        paths.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".sql") }.sorted().toList()
    }
