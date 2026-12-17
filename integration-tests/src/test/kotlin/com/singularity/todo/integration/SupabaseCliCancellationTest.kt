package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The call that is interrupted.
 *
 * A test worker can be stopped while it waits for the CLI: the Gradle worker
 * is cancelled, the CI job is cancelled, the thread that ran the test is
 * asked to stop. The wait for the process then throws
 * `InterruptedException` — and the CLI is still running, with everything it
 * started, on the machine that is running the rest of the suite.
 *
 * The contract of the helper is that the call owns the processes it starts:
 * when the call returns — or fails, or is interrupted — the CLI and its
 * children are gone. An interrupted call that leaves a CLI behind does not
 * satisfy that contract, and the interruption itself must survive: the
 * caller has to learn that it was interrupted, not that the CLI finished.
 *
 * The CLI here is a script that starts a child of its own and then sleeps.
 * The child inherits the output, so the pipe stays open, and the test can
 * see that the pipe alone does not end the call.
 */
@Tag("slow")
class SupabaseCliCancellationTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `an interrupted call leaves no process behind`() {
        val cliPidFile = tempDir.resolve("cli.pid")
        val childPidFile = tempDir.resolve("child.pid")
        val script = tempDir.resolve("cancellable-cli.sh")
        script.writeText(
            """
            #!/bin/sh
            sleep 300 &
            echo ${'$'}! > '$childPidFile'
            echo ${'$'}${'$'} > '$cliPidFile'
            sleep 300
            """.trimIndent() + "\n",
        )
        script.toFile().setExecutable(true)

        val cli = SupabaseCli(script, timeout = Duration.ofMinutes(5))
        val thrown = CopyOnWriteArrayList<Throwable>()
        val interruptStatus = CopyOnWriteArrayList<Boolean>()
        val caller =
            Thread({
                try {
                    cli.migrationUpAllowingFailure("postgresql://nobody@localhost:1/none", tempDir)
                } catch (failure: Throwable) {
                    thrown.add(failure)
                    // The interrupt status of a thread that caught an
                    // interruption is cleared — the exception IS the signal.
                    interruptStatus.add(Thread.currentThread().isInterrupted)
                }
            }, "cli-caller")
        caller.start()

        // The CLI has to be RUNNING before the call is interrupted: an
        // interruption of a call that has not started yet proves nothing.
        awaitFile(cliPidFile)
        awaitFile(childPidFile)
        val cliPid = cliPidFile.readText().trim().toLong()
        val childPid = childPidFile.readText().trim().toLong()

        caller.interrupt()
        caller.join(CALLER_GRACE_MILLIS)

        assertFalse(
            caller.isAlive,
            "the interrupted call did not return — it is still waiting for the CLI",
        )
        assertTrue(
            thrown.singleOrNull() is InterruptedException,
            "the interruption was lost — the call ended with ${thrown.singleOrNull()}",
        )
        assertEquals(
            listOf(false),
            interruptStatus.toList(),
            "the interrupt status of the thread was not left as the platform leaves it",
        )
        assertFalse(
            isAlive(cliPid),
            "the CLI is still running — the interruption stopped the waiting, not the process",
        )
        assertFalse(
            isAlive(childPid),
            "the child the CLI started is still running — the interruption killed the CLI " +
                "but not everything the CLI had started",
        )
    }

    /** Waits for the file to appear, and fails the test when it does not. */
    private fun awaitFile(file: Path) {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (System.nanoTime() < deadline && !Files.exists(file)) {
            Thread.sleep(20)
        }
        assertTrue(Files.exists(file), "the fake CLI never wrote $file — it did not start")
    }

    /** Whether the process with this number is still running. */
    private fun isAlive(pid: Long): Boolean =
        ProcessHandle
            .of(pid)
            .map { it.isAlive }
            .orElse(false)

    private companion object {
        /** How long the interrupted call is given to return. */
        const val CALLER_GRACE_MILLIS = 60_000L
    }
}
