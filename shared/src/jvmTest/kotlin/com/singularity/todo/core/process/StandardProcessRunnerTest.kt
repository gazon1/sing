package com.singularity.todo.core.process

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@Tag("fast")
@EnabledOnOs(OS.LINUX, OS.MAC)
class StandardProcessRunnerTest {
    @TempDir
    lateinit var tempDir: Path

    private val runner = StandardProcessRunner()

    @Test
    fun `exit code and streams are returned independently`() {
        val result = runner.run(listOf("sh", "-c", "printf result; printf diagnostic >&2; exit 7"), TIMEOUT)
        assertEquals(CommandResult(7, "result", "diagnostic"), result)
        assertEquals(0, runner.run(listOf("sh", "-c", "exit 0"), TIMEOUT).exitCode)
    }

    @Test
    fun `large output on both pipes is drained completely`() {
        val result =
            runner.run(
                listOf("sh", "-c", "head -c 300000 /dev/zero | tr '\\0' x; head -c 400000 /dev/zero | tr '\\0' y >&2"),
                TIMEOUT,
            )
        assertEquals(0, result.exitCode)
        assertEquals("x".repeat(300_000), result.stdout)
        assertEquals("y".repeat(400_000), result.stderr)
    }

    @Test
    fun `bounded storage still drains the entire stream`() {
        val result =
            StandardProcessRunner(outputLimit = 4).run(
                listOf("sh", "-c", "head -c 300000 /dev/zero | tr '\\0' x"),
                TIMEOUT,
            )
        assertEquals(0, result.exitCode)
        assertEquals("xxxx", result.stdout)
        assertTrue(result.note.orEmpty().contains("output truncated"))
    }

    @Test
    fun `the truncation notice names the exact number of dropped bytes`() {
        val result =
            StandardProcessRunner(outputLimit = 4).run(
                listOf("sh", "-c", "printf 0123456789"),
                TIMEOUT,
            )
        assertEquals("0123", result.stdout)
        assertEquals("output truncated: 6 more bytes (limit is 4 bytes)", result.note)
    }

    @Test
    fun `a bounded error stream still drains and the command finishes`() {
        // The limit belongs to the STORAGE, not to the reading: a stream that
        // has reached it keeps being read, so the command that fills it does
        // not wait for a reader that stopped reading.
        val result =
            StandardProcessRunner(outputLimit = 4).run(
                listOf("sh", "-c", "head -c 300000 /dev/zero | tr '\\0' x >&2; printf done"),
                TIMEOUT,
            )
        assertEquals(0, result.exitCode)
        assertEquals("xxxx", result.stderr)
        assertEquals("done", result.stdout)
        assertTrue(result.note.orEmpty().contains("output truncated: 299996 more bytes (limit is 4 bytes)"))
    }

    @Test
    fun `merged streams keep both diagnostics in the output`() {
        val result =
            StandardProcessRunner(mergeError = true).run(
                listOf("sh", "-c", "printf result; printf diagnostic >&2"),
                TIMEOUT,
            )
        assertEquals(0, result.exitCode)
        assertEquals("resultdiagnostic", result.stdout)
        assertEquals("", result.stderr)
    }

    @Test
    fun `arguments directory environment and input reach the command`() {
        val result =
            runner.run(
                listOf("sh", "-c", "printf '%s\\n' \"\$1\" \"\$VALUE\"; pwd; cat", "sh", "a; echo b"),
                TIMEOUT,
                tempDir,
                mapOf("VALUE" to "hello world"),
                stdin = "input",
            )
        assertEquals("a; echo b\nhello world\n${tempDir.toRealPath()}\ninput", result.stdout)
        assertEquals(0, result.exitCode)
    }

    @Test
    fun `missing executable is a start failure`() {
        assertFailsWith<IOException> {
            runner.run(listOf(tempDir.resolve("missing").toString()), TIMEOUT)
        }
    }

    @Test
    fun `an empty input reaches the command as the end of the input`() {
        val result = runner.run(listOf("sh", "-c", "cat"), TIMEOUT, stdin = "")
        assertEquals(0, result.exitCode)
        assertEquals("", result.stdout)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `a command without input does not inherit the input of the caller`() {
        // The input of the caller is the input of the BUILD: a command that
        // reads it takes the bytes the build was going to read. The runner is
        // for finite commands, so the absence of an input is the end of the
        // input — and the end of the input belongs to the command alone.
        val result = runner.run(listOf("sh", "-c", "readlink /proc/self/fd/0"), TIMEOUT)
        assertEquals(0, result.exitCode)
        val command = result.stdout.trim()
        val caller = ownInput()
        assertNotEquals(
            caller,
            command,
            "the command inherited the input of the caller ($caller) — a command that reads it " +
                "takes the bytes the caller was going to read",
        )
    }

    /** The input of this JVM, as the kernel sees it. */
    private fun ownInput(): String =
        runCatching { Files.readSymbolicLink(Path.of("/proc/self/fd/0")).toString() }.getOrElse { "unknown" }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `a command without input reads the end of the input instead of waiting for it`() {
        val result = runner.run(listOf("sh", "-c", "cat; echo done"), TIMEOUT)
        assertEquals(0, result.exitCode)
        assertEquals("done", result.stdout.trim())
    }

    @Test
    fun `timeout bounds reading and terminates the command`() {
        val pidFile = tempDir.resolve("timeout.pid")
        val started = System.nanoTime()
        try {
            val failure =
                assertFailsWith<ProcessTimeoutException> {
                    runner.run(waitingCommand(pidFile), Duration.ofSeconds(1))
                }
            assertEquals("ready", failure.stdout)
            assertIs<TimeoutException>(failure.cause)
            assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(10))
            assertFalse(isAlive(awaitPid(pidFile)))
        } finally {
            removeFixture(pidFile)
        }
    }

    @Test
    fun `interruption terminates the command before returning`() {
        val pidFile = tempDir.resolve("interruption.pid")
        val failure = AtomicReference<Throwable>()
        val caller =
            Thread {
                try {
                    runner.run(waitingCommand(pidFile), TIMEOUT)
                } catch (stopped: Throwable) {
                    failure.set(stopped)
                }
            }
        caller.start()
        try {
            val pid = awaitPid(pidFile)
            caller.interrupt()
            caller.join(10_000)
            assertFalse(caller.isAlive)
            assertIs<InterruptedException>(failure.get())
            assertFalse(isAlive(pid))
        } finally {
            caller.interrupt()
            removeFixture(pidFile)
            caller.join(10_000)
        }
    }

    private fun waitingCommand(pidFile: Path): List<String> =
        listOf("sh", "-c", "echo \$\$ > \"\$1\"; printf ready; exec sleep 300", "sh", pidFile.toString())

    // The PID is written by a PROCESS this JVM started, so there is no virtual
    // clock to advance: the only way to see the file is to look again. The
    // sleep is the poll interval, not a wait for a condition — 10 ms of a
    // 30 s budget, and the loop stops the moment the file is there.
    @Suppress("ThreadSleepInTest")
    private fun awaitPid(pidFile: Path): Long {
        val deadline = System.nanoTime() + TIMEOUT.toNanos()
        while (System.nanoTime() < deadline) {
            runCatching { pidFile.readText().trim().toLongOrNull() }.getOrNull()?.let { return it }
            Thread.sleep(10)
        }
        error("the command did not write its PID")
    }

    private fun isAlive(pid: Long): Boolean = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    private fun removeFixture(pidFile: Path) {
        runCatching { pidFile.readText().trim().toLong() }.getOrNull()?.let { pid ->
            ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
        }
    }

    private companion object {
        val TIMEOUT: Duration = Duration.ofSeconds(30)
    }
}
