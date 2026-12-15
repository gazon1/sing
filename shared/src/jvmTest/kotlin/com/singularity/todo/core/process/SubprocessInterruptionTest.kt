package com.singularity.todo.core.process

import org.junit.jupiter.api.Tag
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Deterministic coverage of the blocking wait's interruption and timeout lifecycle.
 *
 * [SubprocessTest] exercises real child processes; this class uses a controllable [Process] fake
 * so the interrupt, SIGTERM/SIGKILL escalation and reap behaviour are asserted without real
 * sleeps, signals or systemd. The seam under test is the internal `Subprocess.awaitExitCode`,
 * which `runQuietly` delegates to after starting the child.
 */
@Tag("fast")
class SubprocessInterruptionTest {
    private class FakeProcess(
        private val unboundedWaitThrows: Boolean = false,
        initialTimedResults: List<Boolean> = emptyList(),
    ) : Process() {
        var destroyCount = 0
        var destroyForciblyCount = 0
        val timedWaitCalls = mutableListOf<Long>()

        /** Result of each timed `waitFor` in call order; when empty, timed waits report reaped. */
        val timedResults = initialTimedResults.toMutableList()
        private var timedIndex = 0

        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

        override fun getInputStream(): InputStream = InputStream.nullInputStream()

        override fun getErrorStream(): InputStream = InputStream.nullInputStream()

        override fun waitFor(): Int {
            if (unboundedWaitThrows) throw InterruptedException("simulated interrupt")
            return 0
        }

        override fun waitFor(
            timeout: Long,
            unit: TimeUnit,
        ): Boolean {
            timedWaitCalls += timeout
            if (timedResults.isNotEmpty()) {
                // Stay on the last programmed result if more reap calls arrive than expected.
                val result = timedResults[timedIndex.coerceAtMost(timedResults.lastIndex)]
                timedIndex++
                return result
            }
            return true
        }

        override fun exitValue(): Int = 0

        override fun destroy() {
            destroyCount++
        }

        override fun destroyForcibly(): Process {
            destroyForciblyCount++
            return this
        }

        override fun isAlive(): Boolean = destroyCount == 0
    }

    @Test
    fun `a normal wait returns the exit code without destroying`() {
        val process = FakeProcess()

        val result = Subprocess.awaitExitCode(process, timeoutMillis = 0L, argv = listOf("echo"))

        assertEquals(0, result)
        assertEquals(0, process.destroyCount, "a clean exit needs no destroy")
    }

    @Test
    fun `an interrupted wait destroys the child and restores the interrupt flag`() {
        // Clear any flag left on this test thread before arranging the interrupt.
        Thread.interrupted()
        val process = FakeProcess(unboundedWaitThrows = true)

        val result: Int
        val flagRestored: Boolean
        try {
            result = Subprocess.awaitExitCode(process, timeoutMillis = 0L, argv = listOf("sh", "-c", "sleep 30"))
            flagRestored = Thread.currentThread().isInterrupted
        } finally {
            // The production code re-sets the flag; clear it so it cannot leak to later tests.
            Thread.interrupted()
        }

        assertEquals(-1, result, "an interrupted wait keeps the existing -1 failure contract")
        assertEquals(1, process.destroyCount, "the child must be destroyed when the wait is interrupted")
        assertEquals(0, process.destroyForciblyCount, "a destroy that reaps needs no force-kill")
        assertTrue(flagRestored, "the thread interrupt status must be restored after the catch")
    }

    @Test
    fun `a bounded timeout destroys the child and returns the timeout code`() {
        val process =
            FakeProcess(
                // The first timed wait is the bounded waitFor(timeoutMillis): still running (false).
                // The grace reap after SIGTERM (timeout 1000) reports the child exited (true).
                initialTimedResults = listOf(false, true),
            )

        val result = Subprocess.awaitExitCode(process, timeoutMillis = 10_000L, argv = listOf("systemctl"))

        assertEquals(-1, result, "timeout/interrupt/failure share the -1 return contract")
        assertEquals(1, process.destroyCount, "SIGTERM destroy must be attempted")
        assertEquals(0, process.destroyForciblyCount, "a child that exits after SIGTERM needs no SIGKILL")
        assertEquals(
            listOf(10_000L, 1_000L),
            process.timedWaitCalls,
            "the bounded wait is followed by one bounded grace reap",
        )
    }

    @Test
    fun `a child that ignores SIGTERM is force killed and reaped`() {
        val process =
            FakeProcess(
                // Bounded wait times out (false); the first grace reap after SIGTERM also times out
                // (false); the reap after destroyForcibly/SIGKILL succeeds (true).
                initialTimedResults = listOf(false, false, true),
            )

        val result = Subprocess.awaitExitCode(process, timeoutMillis = 10_000L, argv = listOf("systemctl"))

        assertEquals(-1, result)
        assertEquals(1, process.destroyCount, "SIGTERM is tried first")
        assertEquals(1, process.destroyForciblyCount, "SIGKILL must follow a SIGTERM the child ignored")
        assertEquals(
            listOf(10_000L, 1_000L, 1_000L),
            process.timedWaitCalls,
            "initial bounded wait, SIGTERM grace reap, then SIGKILL grace reap",
        )
    }
}
