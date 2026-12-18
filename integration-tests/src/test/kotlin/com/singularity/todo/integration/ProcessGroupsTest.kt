package com.singularity.todo.integration

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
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
        val cli = ProcessGroups.start(listOf("/bin/sh", "-c", "sleep 30"))
        try {
            val group = assertNotNull(cli.group, "the CLI was not given a session of its own")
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
        } finally {
            cli.process.destroyForcibly()
        }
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

    private companion object {
        /** How long a session is given to die. */
        const val KILL_GRACE_MILLIS: Long = 10_000L
    }
}
