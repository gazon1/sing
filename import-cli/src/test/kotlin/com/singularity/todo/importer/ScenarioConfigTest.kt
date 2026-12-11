package com.singularity.todo.importer

import com.singularity.todo.core.backup.BackupDomain

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ScenarioConfigTest {
    @Test
    fun `the minimal scenario resolves its explicit overrides`() {
        val config = ScenarioConfigLoader.load(scenarioPath("minimal.json"))
        val params = ScenarioConfigLoader.resolve(config)

        assertEquals(1L, params.seed)
        assertEquals(null, params.profile)
        assertEquals(20, params.tasks)
        assertEquals(4, params.projects)
        assertEquals(2, params.taskHierarchyDepth)
        assertEquals(0.25, params.subtaskShare)
        assertEquals(4, params.tags)
        assertEquals(0.1, params.dependencyDensity)
        assertEquals(8, params.notes)
        assertEquals(16, params.checklistItems)
        assertEquals(0.75, params.dueDateShare)
        assertEquals(-30, params.dueDateWindowStartDays)
        assertEquals(120, params.dueDateWindowEndDays)
        assertEquals(0.20, params.completedShare)
        assertEquals(0.19, params.nextUpShare)
        assertEquals(0.13, params.inProgressShare)
        assertEquals(listOf(1.0, 1.0, 1.0, 1.0, 1.0), params.priorityWeights)
    }

    @Test
    fun `the demo scenario resolves the named profile defaults`() {
        val config = ScenarioConfigLoader.load(scenarioPath("demo.json"))
        val params = ScenarioConfigLoader.resolve(config)

        assertEquals(424242L, params.seed)
        assertEquals("1k", params.profile)
        val expected = SyntheticBackupGenerator.defaultParams(GenerateProfile.TASKS_1K, seed = 424242L)
        assertEquals(expected, params)
    }

    @Test
    fun `the edge-cases scenario resolves the edge overrides`() {
        val config = ScenarioConfigLoader.load(scenarioPath("edge-cases.json"))
        val params = ScenarioConfigLoader.resolve(config)

        assertEquals(12, params.tasks)
        assertEquals(2, params.projects)
        assertEquals(1, params.taskHierarchyDepth)
        assertEquals(0.0, params.subtaskShare)
        assertEquals(0, params.tags)
        assertEquals(0.0, params.dependencyDensity)
        assertEquals(0, params.notes)
        assertEquals(0, params.checklistItems)
        assertEquals(1.0, params.dueDateShare)
        assertEquals(-5, params.dueDateWindowStartDays)
        assertEquals(-1, params.dueDateWindowEndDays)
        assertEquals(0.5, params.completedShare)
        assertEquals(0.3, params.nextUpShare)
        assertEquals(0.2, params.inProgressShare)
        assertEquals(listOf(0.0, 0.0, 0.0, 1.0, 4.0), params.priorityWeights)
    }

    @Test
    fun `a profile with the seven new override fields applies each one`(
        @TempDir tempDir: Path,
    ) {
        val path =
            writeTemp(
                tempDir,
                "new-overrides.json",
                """{"configVersion": 1, "seed": 42, "profile": "1k", "overrides": {"agendaViews": 10, "taskReminders": 20, "projectReminders": 30, "tagGroups": 40, "projectTagGroups": 50, "savedSearches": 60, "timeEntries": 70}}""",
            )
        val params = ScenarioConfigLoader.resolve(ScenarioConfigLoader.load(path))

        assertEquals(10, params.agendaViews)
        assertEquals(20, params.taskReminders)
        assertEquals(30, params.projectReminders)
        assertEquals(40, params.tagGroups)
        assertEquals(50, params.projectTagGroups)
        assertEquals(60, params.savedSearches)
        assertEquals(70, params.timeEntries)

        val expected =
            SyntheticBackupGenerator.defaultParams(GenerateProfile.TASKS_1K, seed = 42L)
        assertEquals(expected.tasks, params.tasks)
        assertEquals(expected.projects, params.projects)
        assertEquals(expected.tags, params.tags)
    }

    @Test
    fun `a profile with overrides keeps the profile defaults for the other fields`(
        @TempDir tempDir: Path,
    ) {
        val path =
            writeTemp(
                tempDir,
                "precedence.json",
                """{"configVersion": 1, "seed": 42, "profile": "1k", "overrides": {"tasks": 20, "projects": 3}}""",
            )
        val params = ScenarioConfigLoader.resolve(ScenarioConfigLoader.load(path))

        val expected =
            SyntheticBackupGenerator.defaultParams(GenerateProfile.TASKS_1K, seed = 42L).copy(tasks = 20, projects = 3)
        assertEquals(expected, params)
    }

    @Test
    fun `a config with only tasks resolves the custom defaults`(
        @TempDir tempDir: Path,
    ) {
        val path = writeTemp(tempDir, "custom.json", """{"configVersion": 1, "seed": 1, "overrides": {"tasks": 20}}""")
        val params = ScenarioConfigLoader.resolve(ScenarioConfigLoader.load(path))

        assertEquals(SyntheticBackupGenerator.customDefaults(seed = 1L, tasks = 20), params)
    }

    @Test
    fun `an unknown config version is rejected`(
        @TempDir tempDir: Path,
    ) {
        val path = writeTemp(tempDir, "unknown-version.json", """{"configVersion": 2, "seed": 1}""")

        val error = assertFailsWith<IllegalArgumentException> { ScenarioConfigLoader.load(path) }

        assertMessageContains(error, "configVersion 2")
    }

    @Test
    fun `malformed JSON is rejected with an actionable message`(
        @TempDir tempDir: Path,
    ) {
        val path = writeTemp(tempDir, "malformed.json", """{ not json""")

        val error = assertFailsWith<IllegalArgumentException> { ScenarioConfigLoader.load(path) }

        assertMessageContains(error, "not valid JSON")
    }

    @Test
    fun `unknown fields are rejected (strict decoding)`(
        @TempDir tempDir: Path,
    ) {
        val path = writeTemp(tempDir, "unknown-field.json", """{"configVersion": 1, "seed": 1, "bogus": true}""")

        val error = assertFailsWith<IllegalArgumentException> { ScenarioConfigLoader.load(path) }

        assertMessageContains(error, "unknown key")
    }

    @Test
    fun `a missing file is rejected`() {
        val error = assertFailsWith<IllegalArgumentException> { ScenarioConfigLoader.load("no-such-scenario.json") }

        assertMessageContains(error, "does not exist")
    }

    @Test
    fun `an unknown profile is rejected`(
        @TempDir tempDir: Path,
    ) {
        val path = writeTemp(tempDir, "unknown-profile.json", """{"configVersion": 1, "seed": 1, "profile": "5k"}""")
        val error =
            assertFailsWith<IllegalArgumentException> { ScenarioConfigLoader.resolve(ScenarioConfigLoader.load(path)) }

        assertMessageContains(error, "Unknown profile '5k'")
    }

    @Test
    fun `a config without a profile must set tasks`(
        @TempDir tempDir: Path,
    ) {
        val path = writeTemp(tempDir, "no-tasks.json", """{"configVersion": 1, "seed": 1}""")
        val error =
            assertFailsWith<IllegalArgumentException> { ScenarioConfigLoader.resolve(ScenarioConfigLoader.load(path)) }

        assertMessageContains(error, "must set 'tasks' in overrides")
    }

    @Test
    fun `invalid shares in a config fail validation`(
        @TempDir tempDir: Path,
    ) {
        val path =
            writeTemp(
                tempDir,
                "bad-share.json",
                """{"configVersion": 1, "seed": 1, "overrides": {"tasks": 10, "dueDateShare": 1.5}}""",
            )
        val params = ScenarioConfigLoader.resolve(ScenarioConfigLoader.load(path))

        assertFailsWith<IllegalArgumentException> { SyntheticBackupGenerator.validate(params) }
    }

    @Test
    fun `every checked-in scenario generates a valid dataset`() {
        for (name in listOf("minimal.json", "demo.json", "edge-cases.json")) {
            val params = ScenarioConfigLoader.resolve(ScenarioConfigLoader.load(scenarioPath(name)))
            val generated = SyntheticBackupGenerator.generate(params)
            SyntheticBackupValidator.validate(generated.payload)
        }
    }

    @Test
    fun `the same scenario config produces the same dataset`() {
        val config = ScenarioConfigLoader.load(scenarioPath("minimal.json"))
        val params = ScenarioConfigLoader.resolve(config)
        val a = SyntheticBackupPreparator().prepare(SyntheticBackupGenerator.generate(params))
        val b =
            SyntheticBackupPreparator().prepare(
                SyntheticBackupGenerator.generate(
                    ScenarioConfigLoader.resolve(ScenarioConfigLoader.load(scenarioPath("minimal.json"))),
                ),
            )

        assertEquals(a.dataset.payload, b.dataset.payload)
        assertEquals(a.payloadChecksum, b.payloadChecksum)
        assertEquals(BackupDomain.sha256Hex(a.payloadBytes), a.payloadChecksum)
    }

    private fun assertMessageContains(
        error: IllegalArgumentException,
        expected: String,
    ) {
        assertTrue(
            error.message?.contains(expected) == true,
            "message was: ${error.message}",
        )
    }

    private fun scenarioPath(name: String): String = "scenarios/$name"

    private fun writeTemp(
        tempDir: Path,
        name: String,
        text: String,
    ): String {
        val file = tempDir.resolve(name)
        file.toFile().writeText(text)
        return file.toAbsolutePath().toString()
    }
}
