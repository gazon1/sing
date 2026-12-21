package com.singularity.todo.importer

import com.github.ajalt.clikt.core.parse
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The `--config` flag of the `generate` command: only the output/form flags
 * may accompany it, and the sidecar records the config schema version.
 */
class ScenarioConfigCliTest {
    @Test
    fun `a config combined with any param flag is rejected`(
        @TempDir tempDir: Path,
    ) {
        for ((flag, value) in PARAM_FLAGS) {
            val output = tempDir.resolve("out.zip").toString()
            val error =
                assertFailsWith<IllegalStateException> {
                    GenerateCommand()
                        .parse(
                            listOf(
                                "--config",
                                scenarioPath("demo.json"),
                                "--output",
                                output,
                                flag,
                                value,
                            ),
                        )
                }

            assertTrue(
                "--config owns the params" in (error.message ?: ""),
                "message was: ${error.message}",
            )
        }
    }

    @Test
    fun `a missing config file fails before any output`(
        @TempDir tempDir: Path,
    ) {
        val output = tempDir.resolve("missing.zip")

        val error =
            assertFailsWith<IllegalArgumentException> {
                GenerateCommand()
                    .parse(
                        listOf(
                            "--config",
                            tempDir.resolve("no-such-scenario.json").toString(),
                            "--output",
                            output.toString(),
                        ),
                    )
            }

        assertTrue("does not exist" in (error.message ?: ""), "message was: ${error.message}")
        assertTrue(!output.toFile().exists(), "no output may be created by a failed config load")
    }

    @Test
    fun `a config run writes the dataset and a sidecar with the config version`(
        @TempDir tempDir: Path,
    ) {
        val output = tempDir.resolve("minimal.zip")
        GenerateCommand()
            .parse(listOf("--config", scenarioPath("minimal.json"), "--output", output.toString()))

        assertTrue(output.toFile().isFile, "the archive was not written: $output")
        val sidecar = tempDir.resolve("minimal.zip.manifest.json")
        val text = sidecar.toFile().readText()
        assertTrue("\"configVersion\":1" in text, "sidecar does not record the config version: $text")
    }

    @Test
    fun `a config run with --format dir writes a dataset directory and the sidecar`(
        @TempDir tempDir: Path,
    ) {
        val output = tempDir.resolve("dataset")
        GenerateCommand()
            .parse(
                listOf(
                    "--config",
                    scenarioPath("minimal.json"),
                    "--output",
                    output.toString(),
                    "--format",
                    "dir",
                ),
            )

        val directory = output.toFile()
        assertTrue(File(directory, "manifest.json").isFile, "the dataset directory has no manifest.json")
        assertTrue(File(directory, "payload.json").isFile, "the dataset directory has no payload.json")
        val sidecar = File(directory, SIDECAR_NAME)
        val text = sidecar.readText()
        assertTrue("\"configVersion\":1" in text, "sidecar does not record the config version: $text")
    }

    @Test
    fun `an invalid config fails before any output`(
        @TempDir tempDir: Path,
    ) {
        val configPath = tempDir.resolve("bad.json")
        configPath.toFile().writeText("""{"configVersion": 1, "seed": 1, "overrides": {"tasks": 0}}""")
        val output = tempDir.resolve("out.zip")

        val error =
            assertFailsWith<IllegalArgumentException> {
                GenerateCommand()
                    .parse(
                        listOf(
                            "--config",
                            configPath.toAbsolutePath().toString(),
                            "--output",
                            output.toString(),
                        ),
                    )
            }

        assertTrue("tasks must be > 0" in (error.message ?: ""), "message was: ${error.message}")
        assertTrue(!output.toFile().exists(), "no output may be created by an invalid config")
        val leftovers = tempDir.toFile().listFiles() ?: emptyArray()
        assertTrue(leftovers.none { it.name.endsWith(".zip") }, "leftover output: ${leftovers.joinToString()}")
    }

    private fun scenarioPath(name: String): String = "scenarios/$name"

    private companion object {
        /** Every parameter flag of the `generate` command, with a sample value. */
        val PARAM_FLAGS: List<Pair<String, String>> =
            listOf(
                "--seed" to "5",
                "--profile" to "1k",
                "--tasks" to "5",
                "--projects" to "1",
                "--task-hierarchy-depth" to "1",
                "--subtask-share" to "0.5",
                "--tags" to "1",
                "--dependency-density" to "0.1",
                "--notes" to "1",
                "--checklist-items" to "1",
                "--due-date-share" to "0.5",
                "--due-date-window-start-days" to "-30",
                "--due-date-window-end-days" to "120",
                "--completed-share" to "0.5",
                "--next-up-share" to "0.2",
                "--in-progress-share" to "0.1",
                "--priority-weights" to "1,1,1,1,1",
                "--agenda-views" to "1",
                "--task-reminders" to "1",
                "--project-reminders" to "1",
                "--tag-groups" to "1",
                "--project-tag-groups" to "1",
                "--saved-searches" to "1",
                "--time-entries" to "1",
            )

        const val SIDECAR_NAME = "dataset.json"
    }
}
