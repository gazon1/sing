package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The CLI that leaves a child behind.
 *
 * A CLI that starts a helper and then exits leaves that helper holding the
 * CLI's output — the pipe stays open, so the reader waits for an EOF that
 * never comes. Two things have to be true of the call that watches such a
 * CLI: it finishes in a bounded time, and it does not leave the child
 * running.
 *
 * The second one is the one that needs a test of its own. The JVM can list
 * the children of a process only while that process is alive: once it is
 * reaped, the list is empty and the child is an orphan the JVM cannot name
 * any more. A supervision that looked for the child after the CLI was gone
 * would find nothing, and the child would keep running for the rest of the
 * suite — a process nobody started and nobody stopped.
 *
 * So the child here is NOT given a window to be seen in. The CLI starts it and
 * exits at once: the child is born and its parent is gone before anything
 * could ask about it. A supervision that collects the children by asking
 * loses it, and only an ownership that does not depend on the question — the
 * session the CLI leads — keeps it.
 */
@Tag("slow")
class SupabaseCliOrphanTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `a CLI that leaves a child behind does not outlive the call`() {
        val pidFile = tempDir.resolve("child.pid")
        val script = tempDir.resolve("orphaning-cli.sh")
        script.writeText(
            """
            #!/bin/sh
            echo 'the CLI says hello'
            sleep 300 &
            echo ${'$'}! > '$pidFile'
            exit 0
            """.trimIndent() + "\n",
        )
        script.toFile().setExecutable(true)

        val cli = SupabaseCli(script, timeout = Duration.ofSeconds(30))
        val started = System.nanoTime()

        val result = cli.migrationUpAllowingFailure("postgresql://nobody@localhost:1/none", tempDir)
        val elapsed = Duration.ofNanos(System.nanoTime() - started)

        assertEquals(
            0,
            result.exitCode,
            "the CLI did not finish as it was told to:\n$result",
        )
        assertTrue(
            result.output.contains("the CLI says hello"),
            "what the CLI printed was lost:\n$result",
        )
        assertTrue(
            elapsed < Duration.ofMinutes(1),
            "the call did not finish in bounded time — it took $elapsed, and the child " +
                "the CLI started sleeps for five minutes",
        )

        val pid = pidFile.readText().trim().toLong()
        if (ProcessGroups.supported) {
            assertFalse(
                isAlive(pid),
                "the child the CLI started is still running — the CLI is gone and the child " +
                    "it left behind keeps running, holding the output open",
            )
        }
    }

    /** Whether the process with this number is still running. */
    private fun isAlive(pid: Long): Boolean =
        ProcessHandle
            .of(pid)
            .map { it.isAlive }
            .orElse(false)
}
