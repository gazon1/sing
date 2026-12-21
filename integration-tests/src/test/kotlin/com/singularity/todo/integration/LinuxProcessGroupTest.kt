package com.singularity.todo.integration

import com.singularity.todo.core.process.ProcessTimeoutException
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@Tag("slow")
@EnabledOnOs(OS.LINUX)
class LinuxProcessGroupTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `an orphaned grandchild in a second group of the session receives TERM`() {
        val rootPid = tempDir.resolve("root.pid")
        val childPid = tempDir.resolve("child.pid")
        val grandchildPid = tempDir.resolve("grandchild.pid")
        val grandchildStat = tempDir.resolve("grandchild.stat")
        val received = tempDir.resolve("received")
        val grandchild =
            script(
                "grandchild.sh",
                """
            trap 'echo TERM > "$received"; exit 0' TERM
            cat /proc/${'$'}${'$'}/stat > '$grandchildStat'
            echo ${'$'}${'$'} > '$grandchildPid'
            while :; do sleep 1; done
            """,
            )
        // Bash job control creates a new PGID within the existing session.
        val child = script("child.sh", "set -m\nsh '$grandchild' &\nwait", shell = "/bin/bash")
        val root =
            script(
                "root.sh",
                """
            echo ${'$'}${'$'} > '$rootPid'
            '$child' & echo ${'$'}! > '$childPid'
            while [ ! -s '$grandchildPid' ]; do sleep 0.02; done
            exit 0
            """,
            )
        try {
            val result = LinuxProcessGroup().run(listOf(root.toString()), Duration.ofSeconds(30))
            assertEquals(0, result.exitCode)
            val stat =
                grandchildStat
                    .readText()
                    .substringAfterLast(')')
                    .trim()
                    .split(' ')
            val rootSession = rootPid.readText().trim().toLong()
            assertEquals(rootSession, stat[3].toLong(), "the grandchild must still belong to the root session")
            assertNotEquals(rootSession, stat[2].toLong(), "job control must create another PGID")
            assertEquals("TERM", received.readText().trim())
            assertDead(rootPid, childPid, grandchildPid)
        } finally {
            cleanupFixture(rootPid, childPid, grandchildPid)
        }
    }

    @Test
    fun `a command ignoring TERM is killed after the grace period`() {
        val pidFile = tempDir.resolve("stubborn.pid")
        val stubborn = script("stubborn.sh", "trap '' TERM\necho \$\$ > '$pidFile'\nexec sleep 300")
        try {
            assertFailsWith<ProcessTimeoutException> {
                LinuxProcessGroup().run(listOf(stubborn.toString()), Duration.ofSeconds(1))
            }
            assertDead(pidFile)
        } finally {
            cleanupFixture(pidFile)
        }
    }

    @Test
    fun `an observed nested descendant in a detached session is also released`() {
        val rootPid = tempDir.resolve("root.pid")
        val detachedPid = tempDir.resolve("detached.pid")
        val nestedPid = tempDir.resolve("nested.pid")
        val statFile = tempDir.resolve("detached.stat")
        val detached =
            script(
                "detached.sh",
                """
            cat /proc/${'$'}${'$'}/stat > '$statFile'
            echo ${'$'}${'$'} > '$detachedPid'
            sleep 300 & echo ${'$'}! > '$nestedPid'
            wait
            """,
            )
        val intermediate = script("intermediate.sh", "setsid '$detached' &\nwait")
        val root = script("root.sh", "echo \$\$ > '$rootPid'\n'$intermediate' &\nwait")
        try {
            assertFailsWith<ProcessTimeoutException> {
                LinuxProcessGroup().run(listOf(root.toString()), Duration.ofSeconds(2))
            }
            val detachedSession =
                statFile
                    .readText()
                    .substringAfterLast(')')
                    .trim()
                    .split(' ')[3]
                    .toLong()
            assertNotEquals(rootPid.readText().trim().toLong(), detachedSession)
            assertEquals(detachedPid.readText().trim().toLong(), detachedSession)
            assertDead(rootPid, detachedPid, nestedPid)
        } finally {
            cleanupFixture(rootPid, detachedPid, nestedPid)
        }
    }

    /**
     * The race the polling watcher cannot win.
     *
     * A descendant that leaves the session AND the tree of the CLI between two
     * polls is a descendant nobody asked about: it is not in the session the
     * kill reaches, and it is not in the tree the watcher observed. The only
     * thing that still names it is the output it holds open — and a command
     * that has already finished must not wait for it.
     *
     * The watcher polls once a minute here on purpose: the descendant is born
     * and detached long after the first poll, so it is never observed.
     */
    @Test
    fun `a descendant that left the session and the observed tree is released`() {
        val rootPid = tempDir.resolve("root.pid")
        val escapedPid = tempDir.resolve("escaped.pid")
        val root =
            script(
                "root.sh",
                """
            echo ${'$'}${'$'} > '$rootPid'
            sleep 1
            setsid sh -c 'echo ${'$'}${'$'} > "$escapedPid"; exec sleep 300' &
            while [ ! -s '$escapedPid' ]; do sleep 0.02; done
            exit 0
            """,
            )
        try {
            val result =
                LinuxProcessGroup(pollIntervalMillis = 60_000).run(
                    listOf(root.toString()),
                    Duration.ofSeconds(30),
                )
            assertEquals(0, result.exitCode)
            assertDead(rootPid, escapedPid)
            assertTrue(
                result.note.orEmpty().contains("left the managed session"),
                "the release of the escaped process must be reported: ${result.note}",
            )
        } finally {
            cleanupFixture(rootPid, escapedPid)
        }
    }

    @Test
    fun `repeated cleanup leaves another session running`() {
        val first = ProcessGroups.start(listOf("sleep", "300"))
        val second = ProcessGroups.start(listOf("sleep", "300"))
        val firstSession = checkNotNull(first.group)
        val secondSession = checkNotNull(second.group)
        try {
            assertTrue(ProcessGroups.killSession(firstSession, 10_000))
            assertTrue(ProcessGroups.killSession(firstSession, 10_000))
            assertFalse(first.process.isAlive)
            assertTrue(second.process.isAlive)
        } finally {
            ProcessGroups.killSession(firstSession, 10_000)
            ProcessGroups.killSession(secondSession, 10_000)
        }
    }

    private fun script(
        name: String,
        body: String,
        shell: String = "/bin/sh",
    ): Path =
        tempDir.resolve(name).also { file ->
            file.writeText("#!$shell\n${body.trimIndent()}\n")
            check(file.toFile().setExecutable(true))
        }

    private fun assertDead(vararg files: Path) {
        files.forEach { file ->
            val pid = file.readText().trim().toLong()
            assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false), "PID $pid from $file survived cleanup")
        }
    }

    private fun cleanupFixture(vararg files: Path) {
        files.forEach { file ->
            runCatching { file.readText().trim().toLong() }.getOrNull()?.let { pid ->
                ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
            }
        }
    }
}
