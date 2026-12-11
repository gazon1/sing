package com.singularity.todo.importer

import com.github.ajalt.clikt.core.parse
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The `--config` flag of the `generate` command: only the output/form flags may
 * accompany it, and the sidecar records the config schema version.
 */
class ScenarioConfigCliTest {
    @Test
    fun `a config combined with a per-field flag is rejected`() {
        val error =
            assertFailsWith<IllegalStateException> {
                GenerateCommand()
                    .parse(
                        listOf(
                            "--config",
                            scenarioPath("demo.json"),
                            "--output",
                            "build/tmp/should-not-exist.zip",
                            "--tasks",
                            "5",
                        ),
                    )
            }

        assertTrue("--config owns the params" in (error.message ?: ""), "message was: ${error.message}")
    }

    @Test
    fun `a config combined with --seed is rejected`() {
        val error =
            assertFailsWith<IllegalStateException> {
                GenerateCommand()
                    .parse(
                        listOf(
                            "--config",
                            scenarioPath("demo.json"),
                            "--output",
                            "build/tmp/should-not-exist.zip",
                            "--seed",
                            "5",
                        ),
                    )
            }

        assertTrue("--config owns the params" in (error.message ?: ""), "message was: ${error.message}")
    }

    @Test
    fun `a missing config file fails before any output`() {
        val output = "build/tmp/missing-config.zip"

        val error =
            assertFailsWith<IllegalArgumentException> {
                GenerateCommand()
                    .parse(
                        listOf(
                            "--config",
                            "no-such-scenario.json",
                            "--output",
                            output,
                        ),
                    )
            }

        assertTrue("does not exist" in (error.message ?: ""), "message was: ${error.message}")
        assertTrue(!File(output).exists(), "no output may be created by a failed config load")
    }

    @Test
    fun `a config run writes the dataset and a sidecar with the config version`() {
        val output = "build/tmp/scenario-cli/minimal.zip"
        val command = GenerateCommand()

        command.parse(listOf("--config", scenarioPath("minimal.json"), "--output", output))

        val sidecar = File(output.removeSuffix(".zip") + ".manifest.json")
        assertTrue(File(output).isFile, "the archive was not written: $output")
        val text = sidecar.readText()
        assertTrue("\"configVersion\":1" in text, "sidecar does not record the config version: $text")
    }

    private fun scenarioPath(name: String): String {
        val candidates = listOf("scenarios/$name", "import-cli/scenarios/$name", "$name")
        return candidates.firstOrNull { File(it).isFile }
            ?: error("scenario '$name' not found in ${candidates.joinToString()}")
    }
}
