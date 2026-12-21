package com.singularity.todo.core.process

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.junit.jupiter.api.parallel.Isolated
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
 *
 * ## Why the class is isolated
 *
 * Two of the tests below assert on what was logged, and kermit's log writers are global
 * state: the assertion installs a capturing writer and puts the previous ones back. The
 * suite runs classes and methods concurrently, so two such tests in one class swap the
 * writers under each other and each captures the other's messages — a failure that says
 * nothing about the code under test. The class is therefore isolated and its methods run
 * on one thread, the same way the other tests that touch process-wide state are pinned.
 */
@Tag("fast")
@Isolated
@Execution(ExecutionMode.SAME_THREAD)
class SubprocessInterruptionTest {
    private class FakeProcess(
        private val unboundedWaitThrows: Boolean = false,
        initialTimedResults: List<Boolean> = emptyList(),
        /**
         * When true, every TIMED `waitFor(Long, TimeUnit)` throws [InterruptedException] — the
         * initial bounded wait and each SIGTERM/SIGKILL grace wait — modelling repeated
         * interrupts during cleanup. The no-arg [waitFor] is unaffected.
         */
        private val timedWaitThrows: Boolean = false,
        /**
         * Indices of the TIMED waits (0-based, in call order) that throw [InterruptedException].
         *
         * The finer-grained version of [timedWaitThrows]: it can interrupt the SIGTERM grace
         * wait *without* interrupting the initial bounded wait, which is the shape of a thread
         * that is interrupted again while the cleanup is already running.
         */
        private val interruptOnTimedWait: Set<Int> = emptySet(),
    ) : Process() {
        var destroyCount = 0
        var destroyForciblyCount = 0
        val timedWaitCalls = mutableListOf<Long>()

        /** Result of each timed `waitFor` in call order; when empty, timed waits report reaped. */
        val timedResults = initialTimedResults.toMutableList()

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
            val index = timedWaitCalls.size - 1
            if (timedWaitThrows || index in interruptOnTimedWait) {
                throw InterruptedException("simulated interrupt during timed wait #$index")
            }
            if (timedResults.isNotEmpty()) {
                // Stay on the last programmed result if more reap calls arrive than expected.
                val result = timedResults[minOf(index, timedResults.lastIndex)]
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

    /**
     * Even SIGKILL can fail to confirm a reap (an uninterruptible sleep in D state, a stuck
     * manager). The cleanup must stay bounded and keep the `-1` contract, must not claim the
     * child is gone, and must log the unconfirmed reap with the argv. The three programmed
     * `false` results are: bounded timeout, SIGTERM grace timeout, SIGKILL grace timeout.
     */
    @Test
    fun `a child that ignores SIGTERM and SIGKILL is bounded and reported unconfirmed`() {
        val process =
            FakeProcess(
                initialTimedResults = listOf(false, false, false),
            )
        val writer = CapturingLogWriter()
        val previousWriters = Logger.config.logWriterList
        Logger.setLogWriters(writer)
        try {
            val result =
                Subprocess.awaitExitCode(
                    process,
                    timeoutMillis = 10_000L,
                    argv = listOf("systemctl", "--user", "show-environment"),
                )

            assertEquals(-1, result, "an unconfirmed reap keeps the existing -1 timeout/failure contract")
            assertEquals(1, process.destroyCount, "SIGTERM destroy is attempted first")
            assertEquals(1, process.destroyForciblyCount, "SIGKILL destroyForcibly follows an ignored SIGTERM")
            assertEquals(
                listOf(10_000L, 1_000L, 1_000L),
                process.timedWaitCalls,
                "initial bounded wait, SIGTERM grace reap, then SIGKILL grace reap — all bounded, no infinite wait",
            )

            val subprocessLogs = writer.entries.filter { it.tag == "subprocess" }
            assertTrue(
                subprocessLogs.any {
                    it.severity == Severity.Warn &&
                        it.message.contains("could not be confirmed reaped") &&
                        it.message.contains("systemctl")
                },
                "an unconfirmed SIGKILL reap must be logged as a warning with the argv; " +
                    "entries=${writer.entries.map { "${it.tag}:${it.message}" }}",
            )
        } finally {
            Logger.setLogWriters(previousWriters)
        }
    }

    /**
     * MAJOR-2: a repeated interrupt must not cut the cleanup short.
     *
     * The cleanup is SIGTERM, wait, SIGKILL, wait. An interrupt arriving inside one of
     * those waits used to escape as an exception, which ended the cleanup *before* the
     * SIGKILL — leaving the child alive and unreaped, with the interrupt flag cleared so
     * the caller could not even tell it had been interrupted.
     *
     * Here the interrupt lands in the SIGTERM grace wait. The SIGKILL must still be sent,
     * every wait must stay bounded, and the interrupt flag must be restored afterwards.
     */
    @Test
    fun `an interrupt during cleanup does not stop the SIGKILL escalation`() {
        Thread.interrupted()
        val process =
            FakeProcess(
                // Timed wait #0 (the bounded wait) times out; #1 (the SIGTERM grace wait)
                // is interrupted; #2 (the SIGKILL grace wait) reports the child gone.
                initialTimedResults = listOf(false, false, true),
                interruptOnTimedWait = setOf(1),
            )

        val result: Int
        val flagRestored: Boolean
        try {
            result = Subprocess.awaitExitCode(process, timeoutMillis = 10_000L, argv = listOf("systemctl"))
            flagRestored = Thread.currentThread().isInterrupted
        } finally {
            // The production code re-sets the flag; clear it so it cannot leak to later tests.
            Thread.interrupted()
        }

        assertEquals(-1, result, "a timeout/interrupt keeps the existing -1 failure contract")
        assertEquals(1, process.destroyCount, "SIGTERM is attempted first")
        assertEquals(
            1,
            process.destroyForciblyCount,
            "an interrupt during cleanup must not end the escalation before SIGKILL",
        )
        assertEquals(
            listOf(10_000L, 1_000L, 1_000L),
            process.timedWaitCalls,
            "the bounded wait, the SIGTERM grace wait and the SIGKILL grace wait — all bounded",
        )
        assertTrue(
            flagRestored,
            "the thread interrupt status must be restored even when the interrupt arrived during cleanup",
        )
    }

    /**
     * MAJOR-2: a cleanup that is interrupted throughout cannot claim a reap.
     *
     * Every grace wait is interrupted, so the child's death is never confirmed. The
     * contract says so out loud — the unconfirmed reap is logged with the argv — and the
     * return value stays the -1 failure code. A cleanup that cannot confirm must not
     * report success.
     */
    @Test
    fun `a cleanup interrupted throughout reports an unconfirmed reap`() {
        Thread.interrupted()
        val process =
            FakeProcess(
                initialTimedResults = listOf(false, false, false),
                interruptOnTimedWait = setOf(1, 2),
            )
        val writer = CapturingLogWriter()
        val previousWriters = Logger.config.logWriterList
        Logger.setLogWriters(writer)
        val result: Int
        val flagRestored: Boolean
        try {
            result =
                Subprocess.awaitExitCode(
                    process,
                    timeoutMillis = 10_000L,
                    argv = listOf("systemctl", "--user", "stop", "unit.timer"),
                )
            flagRestored = Thread.currentThread().isInterrupted
        } finally {
            Logger.setLogWriters(previousWriters)
            Thread.interrupted()
        }

        assertEquals(-1, result, "an unconfirmed reap keeps the -1 failure contract")
        assertEquals(1, process.destroyCount, "SIGTERM is attempted first")
        assertEquals(1, process.destroyForciblyCount, "SIGKILL follows an ignored or interrupted SIGTERM")
        assertTrue(
            flagRestored,
            "the interrupt status must survive a cleanup that was interrupted twice",
        )
        val subprocessLogs = writer.entries.filter { it.tag == "subprocess" }
        assertTrue(
            subprocessLogs.any {
                it.severity == Severity.Warn &&
                    it.message.contains("could not be confirmed reaped") &&
                    it.message.contains("unit.timer")
            },
            "an unconfirmed reap must be logged as a warning with the argv; " +
                "entries=${writer.entries.map { "${it.tag}:${it.message}" }}",
        )
    }

    /**
     * MAJOR-2: the interrupt stays the primary cause of the failure.
     *
     * The wait was interrupted, so the call failed because of the interrupt — not
     * because of anything the cleanup did, and not because of an exception escaping. The
     * contract is one exit code for both a timeout and an interrupt, and the cleanup's
     * own trouble is an extra in the log, never a replacement for the reason.
     */
    @Test
    fun `an interrupted wait reports the interrupt, not a cleanup failure`() {
        Thread.interrupted()
        val process = FakeProcess(unboundedWaitThrows = true)

        val result =
            try {
                Subprocess.awaitExitCode(process, timeoutMillis = 0L, argv = listOf("sh", "-c", "sleep 30"))
            } finally {
                Thread.interrupted()
            }

        assertEquals(-1, result, "the interrupt is reported through the -1 failure contract")
        assertEquals(1, process.destroyCount, "the child is still destroyed after an interrupt")
    }

    private class CapturingLogWriter : LogWriter() {
        val entries = mutableListOf<LogEntry>()

        override fun log(
            severity: Severity,
            message: String,
            tag: String,
            throwable: Throwable?,
        ) {
            entries += LogEntry(severity, tag, message)
        }
    }

    private data class LogEntry(val severity: Severity, val tag: String, val message: String)
}
