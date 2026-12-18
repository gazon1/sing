package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The session the CLI owns.
 *
 * The JVM can name the descendants of a process only while that process is
 * alive, and only by asking. A child that is born and orphaned between two
 * questions is a child nobody asked about — and it is exactly the child that
 * holds the output of a CLI open after the CLI is gone.
 *
 * The ownership that does not depend on the question is a session: the CLI
 * leads one, every process it starts carries it, and the kill of the session
 * reaches the children that were never seen. These tests are the evidence of
 * that claim — and of the limit of it, because a process that leaves the
 * session is not in it any more.
 */
@Tag("slow")
class ProcessGroupsTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `the CLI leads a session of its own`() {
        val pidFile = tempDir.resolve("child.pid")
        // The CLI leads the session AND starts a child in it: the child is
        // what the cleanup has to reach, and the cleanup of the CLI alone does
        // not reach it — the CLI is one process and the child is another.
        val cli =
            ProcessGroups.start(
                listOf(
                    "/bin/sh",
                    "-c",
                    "sleep 300 & echo \$! > $pidFile; sleep 300",
                ),
            )
        val group = assertNotNull(cli.group, "the CLI was not given a session of its own")
        val child = awaitPid(pidFile)
        try {
            assertEquals(
                cli.process.pid(),
                group.session,
                "the session of the CLI is not the CLI's own — the CLI does not lead it",
            )
            assertNotEquals(
                ProcessGroups.ownSessionId(),
                group.session,
                "the CLI was put in the session of the test JVM — a kill of that session " +
                    "would kill the test run with it",
            )
            assertTrue(
                isAlive(child),
                "the child of the CLI is not running — the test proves nothing",
            )
        } finally {
            // The WHOLE session, and not the CLI alone: the child carries the
            // session, and a test that kills the CLI and leaves the child is
            // a test that leaves a process on the machine.
            assertTrue(
                ProcessGroups.killSession(group.session, KILL_GRACE_MILLIS),
                "the session of the CLI did not die",
            )
            cli.process.waitFor(KILL_GRACE_MILLIS, TimeUnit.MILLISECONDS)
            // The wait is a WAIT and not a nap: the process is asked when it
            // is gone, and the ask is given a deadline.
            awaitExit(child)
        }
        assertFalse(
            isAlive(child),
            "the test left the child of the CLI running — the session it led was not released",
        )
    }

    @Test
    fun `the kill of the session reaches a child nobody asked about`() {
        val pidFile = tempDir.resolve("child.pid")
        // The child is born and the CLI is gone before anything could ask
        // about it: the parent exits at once, and the child is an orphan the
        // JVM cannot enumerate.
        val cli =
            ProcessGroups.start(
                listOf(
                    "/bin/sh",
                    "-c",
                    "sleep 300 & echo \$! > $pidFile; exit 0",
                ),
            )
        val group = assertNotNull(cli.group, "the CLI was not given a session of its own")
        cli.process.waitFor()
        val child = pidFile.readText().trim().toLong()
        assertTrue(isAlive(child), "the child of the CLI is not running — the test proves nothing")

        assertTrue(
            ProcessGroups.killSession(group.session, KILL_GRACE_MILLIS),
            "the session of the CLI did not die",
        )
        assertFalse(
            isAlive(child),
            "the child the CLI left behind is still running — the kill of the session did not " +
                "reach a child that was never seen",
        )
    }

    @Test
    fun `a process that left the session is not reached by the kill of the session`() {
        val pidFile = tempDir.resolve("escaped.pid")
        // The helper leaves the session of the CLI and keeps running there.
        // The kill of the session cannot reach it — the session is a property
        // of a process, and this one no longer carries it.
        val cli =
            ProcessGroups.start(
                listOf(
                    "/bin/sh",
                    "-c",
                    "setsid sleep 300 & echo \$! > $pidFile; exit 0",
                ),
            )
        val group = assertNotNull(cli.group, "the CLI was not given a session of its own")
        cli.process.waitFor()
        val escaped = pidFile.readText().trim().toLong()
        try {
            assertTrue(
                ProcessGroups.killSession(group.session, KILL_GRACE_MILLIS),
                "the session of the CLI did not die",
            )
            assertTrue(
                isAlive(escaped),
                "the process that left the session was killed by the kill of the session — the " +
                    "limit of the contract is that such a process is NOT reached, and the " +
                    "supervision names it while the CLI is alive instead",
            )
        } finally {
            // The limit is a limit of the CONTRACT, not a licence to leave a
            // process on the machine: the test ends what it started.
            ProcessHandle.of(escaped).ifPresent { handle -> handle.destroyForcibly() }
        }
    }

    /** Whether the process with this number is still running. */
    private fun isAlive(pid: Long): Boolean =
        ProcessHandle
            .of(pid)
            .map { it.isAlive }
            .orElse(false)

    /** The number the CLI wrote into the file, once it wrote one. */
    private fun awaitPid(pidFile: Path): Long {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PID_WAIT_SECONDS)
        while (System.nanoTime() < deadline) {
            val written = runCatching { pidFile.readText().trim().toLongOrNull() }.getOrNull()
            if (written != null) return written
            Thread.sleep(10)
        }
        error("the CLI did not write the number of its child into $pidFile within $PID_WAIT_SECONDS s")
    }

    /** Waits for the process to be gone, within the timeout of the test. */
    private fun awaitExit(pid: Long) {
        val handle = ProcessHandle.of(pid).orElse(null) ?: return
        try {
            handle.onExit().get(KILL_GRACE_MILLIS, TimeUnit.MILLISECONDS)
        } catch (timeout: TimeoutException) {
            error(
                "the process $pid was still running after $KILL_GRACE_MILLIS ms — the " +
                    "session was not released: $timeout",
            )
        }
    }

    private companion object {
        /** How long a session is given to die. */
        const val KILL_GRACE_MILLIS: Long = 10_000L

        /** How long the CLI is given to write the number of its child. */
        const val PID_WAIT_SECONDS: Long = 10L
    }
}
