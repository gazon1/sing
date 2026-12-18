package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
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
        val cliPid = awaitPid(cliPidFile)
        val childPid = awaitPid(childPidFile)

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

    @Test
    fun `an interruption while the output is being read is not swallowed`() {
        val cliPidFile = tempDir.resolve("done-cli.pid")
        val escapedPidFile = tempDir.resolve("escaped.pid")
        val script = detachingScript(cliPidFile, escapedPidFile)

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
            awaitPid(escapedPidFile)
            awaitDeath(cliPid)
            // The signal comes from finishReading immediately before join.
            // Even if the interrupt arrives just before join, it is observed
            // by that wait on the still-live reader.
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
        } finally {
            // The helper left the session of the CLI and the tree of the CLI,
            // so the call does not own it — that is the documented limit of
            // the contract. The test cleans up after it itself.
            caller.interrupt()
            caller.join(CALLER_GRACE_MILLIS)
            val escapedPid = runCatching { escapedPidFile.readText().trim().toLong() }.getOrNull()
            escapedPid?.let { pid ->
                ProcessHandle.of(pid).ifPresent { handle -> handle.destroyForcibly() }
                awaitDeath(pid)
            }
            reader.get()?.let { pump ->
                pump.join(CALLER_GRACE_MILLIS)
                assertFalse(pump.isAlive, "the test left the output reader running")
            }
            assertFalse(caller.isAlive, "the test left the CLI caller running")
        }
    }

    private fun detachingScript(
        cliPidFile: Path,
        escapedPidFile: Path,
    ): Path {
        val script = tempDir.resolve("detaching-cli.sh")
        // The helper leaves the session of the CLI and keeps the output pipe
        // open: the reader waits for an EOF that is never going to come, and
        // the call is therefore in the middle of the wait for the reader when
        // the interruption arrives. The wait for the reader is bounded, and
        // the bound must not be the end of the story: a cancellation that the
        // wait swallows comes back as a successful call.
        script.writeText(
            """
            #!/bin/sh
            # The helper leaves the session of the CLI AND the tree of the
            # CLI: it is re-parented to init, so the call does not own it —
            # and it keeps the output open, so the reader waits for an EOF
            # that is never going to come. The call is therefore in the
            # middle of the wait for the reader when the interruption
            # arrives, and the wait must not swallow it.
            setsid sh -c 'sleep 300 & echo ${'$'}! > "${'$'}1"; exit 0' sh '$escapedPidFile' &
            # The helper has to be re-parented before the CLI is gone: a
            # helper that is still a child of the CLI is a child the call
            # owns, and the call kills it — and then there is nothing left
            # to hold the output open, and the call would end in a result
            # instead of in the interruption the test is about.
            while [ ! -s '$escapedPidFile' ]; do sleep 0.05; done
            echo ${'$'}${'$'} > '$cliPidFile'
            """.trimIndent() + "\n",
        )
        script.toFile().setExecutable(true)
        return script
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
