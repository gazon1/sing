package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The timeout, and the fact that it is a timeout.
 *
 * The CLI is given a deadline, and the deadline has to mean something: a CLI
 * that hangs must be KILLED — the CLI itself and everything it started — and
 * the failure must say what the deadline was and what the CLI had printed.
 * A timeout that only stops the waiting is not a timeout: the process is
 * still running, and the machine is still doing the work the test was
 * supposed to have stopped.
 *
 * The CLI here is a script that prints, starts a child of its own and then
 * sleeps: it holds its output open, exactly as a hung CLI does, and it leaves
 * a child that a kill has to reach too.
 */
@Tag("slow")
class SupabaseCliTimeoutTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `a CLI that hangs is killed, and the timeout is reported`() {
        val cliPidFile = tempDir.resolve("cli.pid")
        val childPidFile = tempDir.resolve("child.pid")
        val script = tempDir.resolve("hanging-cli.sh")
        script.writeText(
            """
            #!/bin/sh
            echo "the CLI says hello: ${'$'}*"
            echo 'timeout@secret' >&2
            sleep 300 &
            echo ${'$'}! > '$childPidFile'
            echo ${'$'}${'$'} > '$cliPidFile'
            sleep 300
            """.trimIndent() + "\n",
        )
        script.toFile().setExecutable(true)

        val cli = SupabaseCli(script, timeout = Duration.ofSeconds(5))
        val started = System.nanoTime()

        val failure =
            assertFailsWith<IllegalStateException> {
                cli.migrationUpAllowingFailure(
                    "postgresql://nobody:timeout%40secret@localhost:1/none",
                    tempDir,
                )
            }
        assertFalse(failure.stackTraceToString().contains("timeout%40secret"))
        assertFalse(failure.stackTraceToString().contains("timeout@secret"))
        val elapsed = Duration.ofNanos(System.nanoTime() - started)

        val message = failure.message.orEmpty()
        assertTrue(
            message.contains("did not finish within"),
            "the timeout was not reported:\n$message",
        )
        assertTrue(
            message.contains("5 seconds (5000 ms)"),
            "the failure does not name the timeout that actually fired:\n$message",
        )
        assertTrue(
            message.contains("the CLI says hello"),
            "what the CLI printed before it hung was lost:\n$message",
        )
        assertTrue(
            elapsed < Duration.ofMinutes(2),
            "the timeout did not fire — the call took $elapsed, and the CLI sleeps for five minutes",
        )

        assertFalse(
            isAlive(cliPidFile.readText().trim().toLong()),
            "the CLI is still running — the timeout stopped the waiting, not the process",
        )
        assertFalse(
            isAlive(childPidFile.readText().trim().toLong()),
            "the child the CLI started is still running — the timeout killed the CLI " +
                "but not everything the CLI had started",
        )
    }

    /** Whether the process with this number is still running. */
    private fun isAlive(pid: Long): Boolean =
        ProcessHandle
            .of(pid)
            .map { it.isAlive }
            .orElse(false)
}
