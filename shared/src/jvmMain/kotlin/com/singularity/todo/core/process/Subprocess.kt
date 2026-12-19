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
    private val commandTimeout = Duration.ofMinutes(1)
    private val quietRunner = StandardProcessRunner(outputLimit = 0)
    private val capturingRunner = StandardProcessRunner(outputLimit = 16 * 1024 * 1024, mergeError = true)

    /** Runs the argv list directly and reports -1 if the command could not be executed. */
    fun runQuietly(argv: List<String>): Int =
        runCatching { quietRunner.run(argv, commandTimeout).exitCode }.getOrElse { failure ->
            if (failure is InterruptedException) throw failure
            -1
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
