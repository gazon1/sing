package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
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
        val script = scriptWithChild(cliPidFile, childPidFile)
        val cli = SupabaseCli(script, timeout = Duration.ofMinutes(5))
        val databaseUrl = "postgresql://nobody:fixture%40password@localhost:1/none"
        val thrown = CopyOnWriteArrayList<Throwable>()
        val interruptStatus = CopyOnWriteArrayList<Boolean>()
        val caller =
            Thread({
                try {
                    cli.migrationUpAllowingFailure(databaseUrl, tempDir)
                } catch (failure: Throwable) {
                    thrown.add(failure)
                    interruptStatus.add(Thread.currentThread().isInterrupted)
                }
            }, "cli-caller")
        caller.start()

        // The CLI has to be RUNNING before the call is interrupted: an
        // interruption of a call that has not started yet proves nothing.
        val (cliPid, childPid) =
            try {
                val leader = awaitPid(cliPidFile)
                val child = awaitPid(childPidFile)
                awaitLeaderWait(caller, thrown)
                leader to child
            } finally {
                caller.interrupt()
                caller.join(CALLER_GRACE_MILLIS)
            }

        assertFalse(
            caller.isAlive,
            "the interrupted call did not return — it is still waiting for the CLI",
        )
        assertTrue(
            thrown.singleOrNull() is InterruptedException,
            "the interruption was lost — the call ended with ${thrown.singleOrNull()?.stackTraceToString()}",
        )
        assertEquals(
            listOf(true),
            interruptStatus.toList(),
            "the CLI did not restore the caller's interrupt status",
        )
        val diagnostic = thrown.single().stackTraceToString()
        assertFalse(diagnostic.contains(databaseUrl))
        assertFalse(diagnostic.contains("fixture%40password"))
        assertFalse(diagnostic.contains("fixture@password"))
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

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `an interruption while the output is being read is not swallowed`() {
        val cliPidFile = tempDir.resolve("done-cli.pid")
        val releaseCli = tempDir.resolve("exit-cli")
        val script = waitingScript(cliPidFile, releaseCli)

        val waitingForReader = CountDownLatch(1)
        val reader = AtomicReference<Thread>()
        val cli =
            SupabaseCli(script, Duration.ofMinutes(5)) { pump ->
                reader.set(pump)
                waitingForReader.countDown()
            }
        val thrown = CopyOnWriteArrayList<Throwable>()
        val caller =
            Thread({
                try {
                    cli.migrationUpAllowingFailure("postgresql://nobody@localhost:1/none", tempDir)
                } catch (failure: Throwable) {
                    thrown.add(failure)
                }
            }, "cli-caller-reading")
        caller.start()

        try {
            val cliPid = awaitPid(cliPidFile)
            // The test itself holds the write end open. Session cleanup cannot
            // close it, regardless of when the descendant watcher takes a snapshot.
            Files.newOutputStream(Path.of("/proc/$cliPid/fd/1"), StandardOpenOption.WRITE).use {
                releaseCli.writeText("exit")
                awaitDeath(cliPid)
                assertTrue(waitingForReader.await(CALLER_GRACE_MILLIS, TimeUnit.MILLISECONDS))
                assertTrue(reader.get().isAlive, "the output reader finished before the interruption")
                assertTrue(caller.isAlive, "the call finished before the interruption")

                caller.interrupt()
                caller.join(CALLER_GRACE_MILLIS)

                assertFalse(
                    caller.isAlive,
                    "the interrupted call did not return — it is still waiting for the reader",
                )
                assertTrue(
                    thrown.singleOrNull() is InterruptedException,
                    "the interruption was swallowed by the wait for the reader — the call ended " +
                        "with ${thrown.singleOrNull()}, and a cancelled call must not report success",
                )
                assertFalse(isAlive(cliPid))
            }
        } finally {
            caller.interrupt()
            caller.join(CALLER_GRACE_MILLIS)
            reader.get()?.let { pump ->
                pump.join(CALLER_GRACE_MILLIS)
                assertFalse(pump.isAlive, "the test left the output reader running")
            }
            assertFalse(caller.isAlive, "the test left the CLI caller running")
        }
    }

    private fun scriptWithChild(
        cliPidFile: Path,
        childPidFile: Path,
    ): Path {
        val script = tempDir.resolve("cancellable-cli.sh")
        script.writeText(
            """
            #!/bin/sh
            printf '%s\n' "${'$'}*" >&2
            sleep 300 &
            echo ${'$'}! > '$childPidFile'
            echo ${'$'}${'$'} > '$cliPidFile'
            sleep 300
            """.trimIndent() + "\n",
        )
        script.toFile().setExecutable(true)
        return script
    }

    private fun waitingScript(
        cliPidFile: Path,
        releaseCli: Path,
    ): Path {
        val script = tempDir.resolve("waiting-cli.sh")
        script.writeText(
            """
            #!/bin/sh
            echo ${'$'}${'$'} > '$cliPidFile'
            while [ ! -s '$releaseCli' ]; do sleep 0.02; done
            """.trimIndent() + "\n",
        )
        script.toFile().setExecutable(true)
        return script
    }

    private fun awaitLeaderWait(
        caller: Thread,
        thrown: List<Throwable>,
    ) {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (caller.isAlive && System.nanoTime() < deadline) {
            // The child writes its PID before the launcher has finished checking its session.
            val waiting =
                caller.stackTrace.any {
                    it.className == CompletableFuture::class.java.name && it.methodName == "get"
                }
            if (waiting) return
            Thread.sleep(20)
        }
        val diagnostic = thrown.singleOrNull()?.stackTraceToString().orEmpty()
        error("the CLI caller never waited for the live child\n$diagnostic")
    }

    /** Waits for a complete PID, and fails the test when it is never written. */
    private fun awaitPid(file: Path): Long {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (System.nanoTime() < deadline) {
            val pid = runCatching { file.readText().trim().toLongOrNull() }.getOrNull()
            if (pid != null) return pid
            Thread.sleep(20)
        }
        error("the fake CLI never wrote $file — it did not start")
    }

    /** Waits for the process to be gone, and fails the test when it is not. */
    private fun awaitDeath(pid: Long) {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (System.nanoTime() < deadline && isAlive(pid)) {
            Thread.sleep(20)
        }
        assertFalse(isAlive(pid), "the fake CLI is still running — it was supposed to exit at once")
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
