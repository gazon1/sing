package com.singularity.todo.integration

import com.singularity.todo.core.process.ProcessTimeoutException
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("slow")
class GitHistoryTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `stderr is not part of the file read from git`() {
        val git = script("printf 'file contents'; printf 'warning' >&2")
        assertEquals("file contents", GitHistory.contentAt("commit", "file", tempDir, git = git.toString()))
    }

    @Test
    fun `a failing git command reports its diagnostic`() {
        val git = script("printf 'missing blob' >&2; exit 2")
        val failure =
            assertFailsWith<IllegalStateException> {
                GitHistory.contentAt("commit", "file", tempDir, git = git.toString())
            }
        assertTrue(failure.message.orEmpty().contains("missing blob"))
    }

    @Test
    fun `a stalled git output read is bounded by the timeout`() {
        val pidFile = tempDir.resolve("git.pid")
        val git = script("echo \$\$ > '$pidFile'; printf partial; exec sleep 300")
        val started = System.nanoTime()
        try {
            val failure =
                assertFailsWith<ProcessTimeoutException> {
                    GitHistory.contentAt("commit", "file", tempDir, Duration.ofSeconds(1), git.toString())
                }
            assertEquals("partial", failure.stdout)
            assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(10))
            val pid = pidFile.readText().trim().toLong()
            assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
        } finally {
            runCatching { pidFile.readText().trim().toLong() }.getOrNull()?.let { pid ->
                ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
            }
        }
    }

    private fun script(body: String): Path =
        tempDir.resolve("git.sh").also { file ->
            file.writeText("#!/bin/sh\n$body\n")
            check(file.toFile().setExecutable(true))
        }
}
