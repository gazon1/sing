package com.singularity.todo.core.process

import co.touchlab.kermit.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A child process with both directions open.
 *
 * This is what a line protocol needs: the application writes requests to the child's
 * standard input and reads responses from its standard output, for as long as the
 * conversation lasts.
 *
 * ## Standard error is not the protocol
 *
 * The child's standard error is drained to its own sink and is never folded into the
 * protocol stream. A protocol is a byte stream with a grammar; anything else on it is a
 * parse error waiting for a message that happens to contain a newline. Folding the two
 * together is how a chatty agent turns every diagnostic into a broken frame.
 *
 * ## No read end is closed early
 *
 * The defect this file's KDoc tells at length about — closing a child's read end right
 * after `start()`, which delivers SIGPIPE and kills the child with exit 141 — is the
 * reason the streams here live as long as the process does. [close] is the only thing
 * that closes them, and it closes them *after* the child is gone.
 */
class DuplexProcess internal constructor(
    /** The child. Its handle is what the process tree terminates. */
    val process: Process,
    private val stdin: OutputStream,
    private val stdout: InputStream,
) {
    private val closed = AtomicBoolean(false)

    /**
     * Writes one line to the child's standard input.
     *
     * The newline is part of the line: the protocol is line-delimited, and a line
     * without its terminator is a request the child never sees.
     */
    fun writeLine(line: String) {
        stdin.write((line + "\n").toByteArray())
        stdin.flush()
    }

    /**
     * The child's standard output, line by line, until the stream ends.
     *
     * The read happens on the IO dispatcher; the flow ends when the child closes its
     * output, which is how a child says it is finished.
     *
     * ## Why a closed stream is an end and not a failure
     *
     * The read blocks, and a blocking read cannot be interrupted: when the caller
     * closes the process, the pipe's read end is closed underneath the reader, and the
     * read fails rather than returning. That failure is the *same fact* as the end of
     * the stream — the conversation with the child is over — and it is reported as an
     * error only because the API says so. So it is caught here, and the flow ends the
     * way it ends when the child closes its output.
     *
     * Without this, closing a session leaves a coroutine blocked in a read that only a
     * signal can end, and a test that closes a session waits for a coroutine that will
     * never finish.
     */
    fun stdoutLines(): Flow<String> =
        flow<String> {
            val reader = InputStreamReader(stdout, Charsets.UTF_8)
            try {
                readCappedLines(reader, 1_048_576).asFlow().collect { emit(it) }
            } finally {
                runCatching { reader.close() }
            }
        }.flowOn(Dispatchers.IO)

    /**
     * Waits for the child to exit, up to [timeoutMillis].
     *
     * @return the exit code, or null when the child was still running when the time
     *   ran out. A child that will not exit is a fact the caller has to handle, not an
     *   exception.
     */
    fun awaitExit(timeoutMillis: Long): Int? {
        val exited = process.waitFor(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
        return if (exited) process.exitValue() else null
    }

    /**
     * Closes the pipes.
     *
     * Idempotent, and it closes the child's standard input *first*: that is how the
     * child learns the conversation is over, and a child that waits for input would
     * otherwise keep the pipes open until it is destroyed.
     *
     * The **process** is not closed here. It is ended by the process tree, which owns
     * it and everything it started — a child that is still writing to a closed pipe
     * would be killed by a signal it never saw coming.
     */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { stdin.close() }
        runCatching { stdout.close() }
    }

    internal fun closeQuietly() = close()
}

/** Finite commands use the shared runner; the duplex protocol owns its streams until the conversation ends. */
object Subprocess {
    /**
     * Upper bound for a host command the app waits on synchronously (notification delivery,
     * capability/version probes, notify-send/systemd child processes). A hung child — a
     * notification daemon or user manager that never answers — must not block a delivery or a
     * capability read forever; the wait is bounded and the child is destroyed, returning `-1`
     * on timeout. The systemd runner applies the same 10s policy.
     */
    internal const val HOST_COMMAND_TIMEOUT_MS: Long = 10_000L

    private val commandTimeout = Duration.ofMinutes(1)
    private val quietRunner = StandardProcessRunner(outputLimit = 0)
    private val capturingRunner = StandardProcessRunner(outputLimit = 16 * 1024 * 1024, mergeError = true)
    private val capturedOutputRunner = StandardProcessRunner(outputLimit = MAX_CAPTURED_OUTPUT_CHARS)

    /**
     * Run [argv] and return its exit code, or `-1` if it could not be started or did not finish
     * in time.
     *
     * `-1` rather than a throw: every caller is asking "did this work?", and a missing binary
     * or a hung child is an answer, not an exception.
     *
     * [argv] is a list and is never joined into a shell string. Every caller passes
     * user-authored text through it — a task title, a reminder id — and a shell would give
     * that text a way out of being data.
     *
     * The wait is bounded: [timeoutMillis] is the deadline of the whole execution, the
     * draining of its output included. A non-positive deadline falls back to
     * [HOST_COMMAND_TIMEOUT_MS] rather than to an unbounded wait.
     *
     * The command itself is executed by the shared runner, which owns the process, pumps its
     * streams and stops the child when the deadline expires.
     */
    fun runQuietly(
        argv: List<String>,
        timeoutMillis: Long = HOST_COMMAND_TIMEOUT_MS,
    ): Int =
        runCatching { quietRunner.run(argv, deadline(timeoutMillis)).exitCode }.getOrElse { failure ->
            if (failure is InterruptedException) throw failure
            -1
        }

    /**
     * What a command said, and how it ended.
     *
     * Both halves are needed by a caller that reads a command's answer: the output is
     * the answer, and the exit code says whether the answer may be believed.
     */
    data class CapturedCommand(
        /** The child's exit code, or `-1` when it could not be started or the deadline expired. */
        val exitCode: Int,
        /** What the child wrote to stdout; empty when there was none to read. */
        val stdout: String,
    )

    /**
     * Run [argv] and return its exit code together with what it wrote to stdout.
     *
     * The narrow sibling of [runQuietly] and [runCapturing]: a caller that must read
     * what a command said *and* know whether it succeeded cannot use either of them —
     * one throws the output away, the other throws the exit code away. Reading a unit's
     * properties back from systemd is such a caller: the properties say which moment a
     * timer is armed for, and the exit code says whether the manager answered at all.
     *
     * Standard error is not part of the answer, exactly as in [runQuietly]: nothing here
     * treats a command's diagnostics as data.
     *
     * The wait is bounded by [timeoutMillis], and a child that does not finish in time is
     * stopped and reaped — the result then carries the timeout exit code, so a caller
     * cannot mistake a hung child for an answer. What the child managed to write before the
     * deadline is still reported.
     */
    fun captureOutput(
        argv: List<String>,
        timeoutMillis: Long,
    ): CapturedCommand =
        runCatching {
            val result = capturedOutputRunner.run(argv, deadline(timeoutMillis))
            CapturedCommand(result.exitCode, result.stdout.take(MAX_CAPTURED_OUTPUT_CHARS))
        }.getOrElse { failure ->
            when (failure) {
                is InterruptedException -> throw failure
                is ProcessTimeoutException -> CapturedCommand(-1, failure.stdout.take(MAX_CAPTURED_OUTPUT_CHARS))
                else -> CapturedCommand(-1, "")
            }
        }

    /**
     * The deadline of a command that names none.
     *
     * A finite command always has a finite deadline: an unbounded wait is a hang that
     * reports nothing. A non-positive deadline therefore falls back to the host policy
     * rather than to an endless wait.
     */
    private fun deadline(timeoutMillis: Long): Duration =
        Duration.ofMillis(if (timeoutMillis > 0L) timeoutMillis else HOST_COMMAND_TIMEOUT_MS)

    /**
     * Waits for [process], destroying and reaping it on timeout or interrupt.
     *
     * The seam of the *process lifecycle* — a caller that owns a process and has to be
     * certain that the child is gone. The one-shot commands of this object do not use it:
     * they are executed by the shared runner, which owns the process and stops it itself.
     *
     * Returns the process exit code, [TIMED_OUT_EXIT_CODE] on a bounded timeout, and `-1`
     * when the wait is interrupted — after the child has been destroyed and the calling
     * thread's interrupt status restored.
     */
    internal fun awaitExitCode(
        process: Process,
        timeoutMillis: Long,
        argv: List<String>,
    ): Int =
        try {
            if (timeoutMillis <= 0L) {
                process.waitFor()
            } else if (process.waitFor(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                process.exitValue()
            } else {
                // A user manager that never answers must not leave its child hanging or block
                // the caller forever. SIGTERM, then SIGKILL if it ignores it, and reap the child.
                // Coroutine cancellation alone is not used: it does not stop a JVM Process.
                subprocessLog.w { "subprocess timed out after ${timeoutMillis}ms, destroying child: $argv" }
                destroyAndReap(process, argv)
                TIMED_OUT_EXIT_CODE
            }
        } catch (e: InterruptedException) {
            // The blocking wait was interrupted — the IO dispatcher interrupts a coroutine blocked
            // in waitFor when its job is cancelled. The JVM cleared the interrupt flag when it
            // threw, so without this catch the child would be leaked and the interrupt status
            // would stay swallowed. This is a specific interrupt boundary, not a generic catch.
            subprocessLog.w(e) { "subprocess wait interrupted, destroying child: $argv" }
            // The cleanup runs to its end even if it is interrupted again, and it reports
            // whether the child was confirmed gone. The interrupt stays the primary cause:
            // the return value is the same `-1` for a timeout and for an interrupt, and the
            // cleanup's own trouble is logged as an extra, never as a replacement for the
            // reason the wait ended.
            destroyAndReap(process, argv)
            Thread.currentThread().interrupt()
            TIMED_OUT_EXIT_CODE
        }

    /**
     * SIGTERM the child, give it the grace bound to reap, then SIGKILL and reap it.
     *
     * The waits stay bounded: each grace wait is at most [DESTROY_GRACE_MILLIS], so a child that
     * ignores both signals cannot hang cleanup forever. If even the post-SIGKILL wait returns
     * `false`, the process is not confirmed dead. We do not claim it was terminated: the caller
     * still reports the existing `-1` timeout/interrupt contract, and the unconfirmed reap is
     * logged with the argv so a possibly-leaked child is diagnosable.
     *
     * ## Why a repeated interrupt does not end the cleanup
     *
     * The cleanup is the one place where being interrupted is most damaging: a second
     * interrupt arriving inside a grace wait used to escape as an
     * [java.lang.InterruptedException],
     * which ended the cleanup *before* the SIGKILL escalation and left the child alive and
     * unreaped — while the interrupt flag stayed cleared, so the caller could not even tell
     * that it had been interrupted.
     *
     * So an interrupt during cleanup is caught, remembered, and the escalation continues:
     * SIGTERM, then SIGKILL, each with its own bounded wait. The interrupt flag is restored
     * only after the last wait, because restoring it earlier would make the next `waitFor`
     * throw immediately and cut the escalation short.
     *
     * @return true when the child was confirmed gone, false when its death could not be
     *   confirmed. A false is never reported as a successful reap.
     */
    private fun destroyAndReap(
        process: Process,
        argv: List<String>,
    ): Boolean {
        var interrupted = false
        var confirmed = false
        try {
            // `destroy` is best-effort: a child that is already gone, or a process handle
            // that refuses the signal, must not stop the SIGKILL escalation below.
            runCatching { process.destroy() }
            confirmed = awaitGraceReap(process, argv) { interrupted = true }
            if (!confirmed) {
                runCatching { process.destroyForcibly() }
                confirmed = awaitGraceReap(process, argv) { interrupted = true }
            }
        } finally {
            if (!confirmed) {
                subprocessLog.w {
                    "subprocess child could not be confirmed reaped even after SIGKILL; " +
                        "it may still be alive: $argv"
                }
            }
            // Restored last, on purpose: an interrupt flag set while the cleanup still has a
            // wait to run makes that wait throw at once, which is exactly the escalation this
            // method exists to complete.
            if (interrupted) Thread.currentThread().interrupt()
        }
        return confirmed
    }

    /**
     * One bounded grace wait that survives a repeated interrupt.
     *
     * An interrupt here is reported as "not confirmed" rather than as an exception: the
     * child may or may not be gone, and the caller must go on to the SIGKILL step rather than
     * leave the child alive. [onInterrupted] records the interrupt so the flag can be
     * restored once the whole cleanup is over.
     */
    private fun awaitGraceReap(
        process: Process,
        argv: List<String>,
        onInterrupted: () -> Unit,
    ): Boolean =
        try {
            process.waitFor(DESTROY_GRACE_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            subprocessLog.w(e) { "subprocess cleanup interrupted, escalating to SIGKILL: $argv" }
            onInterrupted()
            false
        }

    /** Captures the legacy combined output, or null on an unsuccessful command. */
    fun runCapturing(
        argv: List<String>,
        stdin: String? = null,
        workingDirectory: File? = null,
    ): String? =
        runCatching {
            val result = capturingRunner.run(argv, commandTimeout, workingDirectory?.toPath(), stdin = stdin)
            result.note?.let { note -> subprocessLog.w { note } }
            result.stdout.takeIf { result.exitCode == 0 }
        }.getOrElse { failure ->
            if (failure is InterruptedException) throw failure
            null
        }

    /**
     * Starts [argv] with both directions open.
     *
     * The child's standard output is the protocol stream, its standard input is where
     * requests go, and its standard error is drained to [stderrSink] on a thread of its
     * own — never into the protocol stream.
     *
     * ## Why standard error is drained rather than ignored
     *
     * A child that writes to standard error and nobody reads it blocks. The pipe buffer
     * is finite (64 KiB on Linux), and an agent that logs a stack trace while it starts
     * up is enough to fill it. The child then waits for a reader that never comes, and
     * the protocol sees a process that started and said nothing.
     *
     * Redirecting it to the null device would avoid the block and lose the diagnostics,
     * and the diagnostics are the difference between "the agent refused to start" and
     * "the agent printed the reason it refused to start" — which is the difference
     * between a support question and a bug report.
     *
     * ## Why it is not folded into the protocol stream
     *
     * The protocol stream is a line-delimited byte stream with a grammar. Diagnostics on
     * it are parse errors, and they arrive at the worst possible moment: in the middle
     * of a frame the application is trying to read.
     *
     * @param workingDirectory the child's working directory, or null to inherit ours.
     * @param stderrSink receives the child's standard error, line by line.
     * @throws java.io.IOException if the child could not be started.
     */
    fun spawnDuplex(
        argv: List<String>,
        workingDirectory: File? = null,
        stderrSink: (String) -> Unit = {},
    ): DuplexProcess {
        val builder = ProcessBuilder(argv).redirectErrorStream(false)
        if (workingDirectory != null) builder.directory(workingDirectory)
        val process = builder.start()
        drainStderr(process.errorStream, stderrSink)
        return DuplexProcess(
            process = process,
            stdin = process.outputStream,
            stdout = process.inputStream,
        )
    }

    /**
     * Reads the child's standard error on a daemon thread until it ends.
     *
     * A thread rather than a coroutine because the drain has to outlive whatever
     * coroutine started the process and must not be cancelled by it: the child is still
     * writing, and a cancelled drain is an unread pipe.
     */
    private fun drainStderr(
        stream: InputStream,
        sink: (String) -> Unit,
    ) {
        Thread({
            runCatching {
                val reader = InputStreamReader(stream, Charsets.UTF_8)
                readCappedLines(reader, 1_048_576).forEach { sink(it) }
                runCatching { reader.close() }
            }
        }, "subprocess-stderr-drain").apply {
            isDaemon = true
            start()
        }
    }
}

private val subprocessLog =
    co.touchlab.kermit.Logger
        .withTag("subprocess")

/** Exit code reported when a bounded subprocess times out; non-zero like any failure. */
private const val TIMED_OUT_EXIT_CODE = -1

/** The most a captured command may say; a host command that writes more is truncated. */
private const val MAX_CAPTURED_OUTPUT_CHARS = 1_048_576

/** How long to wait for SIGTERM to reap a timed-out child before SIGKILL. */
private const val DESTROY_GRACE_MILLIS = 1_000L

/**
 * The child's output, line by line, each line capped at [maxLine] characters.
 *
 * A [Sequence] and not a suspending function, because there are two callers
 * with two different needs: the flow over the child's standard output hands
 * each line to a suspending collector as it arrives, and the thread that drains
 * the child's standard error hands each line to a plain callback. One reader,
 * and neither caller needs a coroutine to call it.
 *
 * `internal` and not `private`, so the reader is testable without a child
 * process: the case that matters — a last line the child did not terminate —
 * was reachable only through a spawned process, and a test that needs a spawn
 * belongs to the slow population, which the pull request does not run.
 */
internal fun readCappedLines(
    reader: java.io.Reader,
    maxLine: Int,
): Sequence<String> =
    sequence {
        val buf = CharArray(8192)
        val line = StringBuilder()
        while (true) {
            val n =
                try {
                    reader.read(buf)
                } catch (e: IOException) {
                    subprocessLog.d(e) { "The child's output ended while it was being read." }
                    -1
                }
            // `break`, not `return@sequence`: the return leaves the builder and the
            // trailing line below is never reached — and the child's last line is
            // not newline-terminated whenever it is not, so it is exactly the line
            // that gets dropped.
            if (n == -1) break
            for (i in 0 until n) {
                val c = buf[i]
                if (c == '\n') {
                    yield(line.toString())
                    line.setLength(0)
                } else if (line.length >= maxLine) {
                    yield(line.toString())
                    line.setLength(0)
                    if (c != '\r') line.append(c)
                } else {
                    line.append(c)
                }
            }
        }
        if (line.isNotEmpty()) yield(line.toString())
    }
