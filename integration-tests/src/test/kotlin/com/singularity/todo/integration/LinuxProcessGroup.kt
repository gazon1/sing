package com.singularity.todo.integration

import com.singularity.todo.core.process.CommandResult
import com.singularity.todo.core.process.ProcessOutputBuffer
import com.singularity.todo.core.process.ProcessRunner
import com.singularity.todo.core.process.ProcessTimeoutException
import org.zeroturnaround.exec.ProcessExecutor
import org.zeroturnaround.exec.stream.PumpStreamHandler
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Finite commands requiring Linux session ownership. zt-exec pumps the streams
 * and supplies the result. The leader's exit is also observed independently:
 * an orphan holding the pipe open must be released before waiting for that result.
 * When session creation is unavailable, the fallback tracks descendants while
 * the leader is alive and reports the weaker guarantee in the result.
 */
internal class LinuxProcessGroup(
    private val mergeError: Boolean = false,
    private val beforeOutputWait: (Thread) -> Unit = {},
    private val pollIntervalMillis: Long = POLL_INTERVAL_MILLIS,
) : ProcessRunner {
    override fun run(
        command: List<String>,
        timeout: Duration,
        workingDirectory: Path?,
        environment: Map<String, String>,
        stdin: String?,
    ): CommandResult {
        require(timeout.toMillis() > 0)
        val deadline = System.nanoTime() + timeout.toNanos()
        val stdout = ProcessOutputBuffer(OUTPUT_LIMIT)
        val stderr = ProcessOutputBuffer(OUTPUT_LIMIT)
        val streams = CliStreams(stdout, stderr, stdin?.byteInputStream())
        val cli = ProcessGroups.start(command, executor(workingDirectory, environment, streams))
        // The pipes of the CLI, read while the CLI is alive: they are the only
        // trace of a process that left both the managed session and the tree
        // the watcher observed. Such a process keeps the output open, and the
        // run waits for the output.
        val owned = Owned(cli, ProcessGroups.pipeInodes(cli.process.pid()))
        var failureTimeout = timeout
        try {
            owned.watcher = watchDescendants(cli, owned.descendants)
            cli.process.onExit().get(remaining(deadline), TimeUnit.NANOSECONDS)
            owned.cleanupAttempted = true
            owned.cleanupFailure = runCatching { release(owned) }.exceptionOrNull()
            streams.reader()?.let(beforeOutputWait)
            val remaining = remaining(deadline)
            if (remaining > READ_GRACE_NANOS) failureTimeout = Duration.ofNanos(READ_GRACE_NANOS)
            val result = cli.future.get(minOf(remaining, READ_GRACE_NANOS), TimeUnit.NANOSECONDS)
            checkCompletion(result.exitValue, owned.cleanupFailure)
            val note = noteOf(cli, owned.cleanupFailure, owned.escaped)
            return CommandResult(result.exitValue, stdout.text(), stderr.text(), note)
        } catch (caught: Throwable) {
            throw failed(caught, owned, stdout, stderr, failureTimeout)
        } finally {
            owned.watcher?.interrupt()
        }
    }

    private fun executor(
        workingDirectory: Path?,
        environment: Map<String, String>,
        streams: CliStreams,
    ): ProcessExecutor =
        ProcessExecutor()
            .directory(workingDirectory?.toFile())
            .environment(environment)
            .redirectErrorStream(mergeError)
            .streams(streams)
            .exitValueAny()

    /**
     * The failure of the run, with everything that was cleaned up on the way
     * to it: the cleanup error never hides the cause, and the cause is never
     * reported without the processes that were released because of it.
     */
    private fun failed(
        caught: Throwable,
        owned: Owned,
        stdout: ProcessOutputBuffer,
        stderr: ProcessOutputBuffer,
        failureTimeout: Duration,
    ): Throwable {
        val failure = if (caught is ExecutionException) caught.cause ?: caught else caught
        if (!owned.cleanupAttempted) {
            runCatching { release(owned) }.onFailure(failure::addSuppressed)
        } else {
            owned.cleanupFailure?.takeIf { it !== failure }?.let(failure::addSuppressed)
        }
        owned.escaped.takeIf { it.isNotEmpty() }?.let { pids ->
            failure.addSuppressed(escapedFailure(pids))
        }
        owned.cli.future.cancel(true)
        if (failure !is TimeoutException) return failure
        val timedOut = ProcessTimeoutException(failureTimeout, stdout.text(), stderr.text(), failure)
        failure.suppressed.forEach(timedOut::addSuppressed)
        return timedOut
    }

    /**
     * What a reader of the result needs to know: the cleanup error, the
     * processes that were found by the output they held, and the weaker
     * guarantee of the fallback when the session is unavailable.
     */
    private fun noteOf(
        cli: CliProcess,
        cleanupFailure: Throwable?,
        escaped: List<Long>,
    ): String? =
        listOfNotNull(
            cleanupFailure?.message,
            escaped.takeIf { it.isNotEmpty() }?.let { pids -> escapedMessage(pids) },
            if (cli.group == null) FALLBACK_NOTE else null,
        ).joinToString("\n").ifEmpty { null }

    private fun escapedMessage(pids: List<Long>): String =
        "processes that left the managed session and held the output were released: " +
            pids.joinToString()

    private fun escapedFailure(pids: List<Long>): IllegalStateException = IllegalStateException(escapedMessage(pids))

    private fun checkCompletion(
        exitCode: Int,
        cleanupFailure: Throwable?,
    ) {
        if (Thread.interrupted()) throw InterruptedException()
        if (exitCode == 0) cleanupFailure?.let { throw it }
    }

    private fun watchDescendants(
        cli: CliProcess,
        descendants: MutableSet<ProcessHandle>,
    ): Thread =
        Thread({
            try {
                while (!Thread.currentThread().isInterrupted && cli.process.isAlive) {
                    collectDescendants(cli, descendants)
                    Thread.sleep(pollIntervalMillis)
                }
            } catch (stopped: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }, "supabase-cli-descendants").apply {
            isDaemon = true
            start()
        }

    /**
     * Every descendant the watcher has seen, whether it is in the managed
     * session or not. A child that is seen inside the session and leaves it
     * afterwards is still ours to release: the session no longer holds it, and
     * the handle is the only thing that still names it.
     */
    private fun collectDescendants(
        cli: CliProcess,
        descendants: MutableSet<ProcessHandle>,
    ) {
        cli.process.descendants().forEach { child -> descendants.add(child) }
    }

    private fun release(owned: Owned) {
        val cli = owned.cli
        val descendants = owned.descendants
        val watcher = owned.watcher
        val pipes = owned.pipes
        val escaped = owned.escaped
        val collectionFailure = runCatching { collectDescendants(cli, descendants) }.exceptionOrNull()
        watcher?.interrupt()
        val sessionFailure =
            runCatching {
                cli.group?.let { group ->
                    check(ProcessGroups.killSession(group, ProcessGroups.KILL_GRACE_MILLIS)) {
                        "the session ${group.session} of the Supabase CLI was not released"
                    }
                }
            }.exceptionOrNull()
        val watcherFailure =
            runCatching {
                watcher?.join(1_000)
                check(watcher?.isAlive != true) { "the descendant watcher did not stop" }
            }.exceptionOrNull()
        if (watcherFailure is InterruptedException) Thread.currentThread().interrupt()
        val known = descendants.toList()
        val nested = runCatching { known.flatMap { it.descendants().toList() } }
        val treeFailure =
            runCatching {
                ProcessGroups.stopHandles(known + nested.getOrDefault(emptyList()) + cli.process.toHandle())
            }.exceptionOrNull()
        // The processes that still hold the output of the CLI. The session does
        // not reach them — they left it — and the tree the watcher observed
        // does not either: they were never in it. The pipe does: a process
        // that holds the writing end of the output keeps the command from
        // coming back, and a command that has finished must not wait for it.
        val holderFailure =
            runCatching {
                val holders = ProcessGroups.pipeHolders(pipes)
                val handles = holders.mapNotNull { pid -> ProcessHandle.of(pid).orElse(null) }
                if (handles.isNotEmpty()) {
                    escaped.addAll(holders)
                    ProcessGroups.stopHandles(handles)
                }
            }.exceptionOrNull()
        val failures =
            listOfNotNull(
                collectionFailure,
                sessionFailure,
                watcherFailure?.takeUnless { it is InterruptedException },
                nested.exceptionOrNull(),
                treeFailure,
                holderFailure,
            )
        failures.firstOrNull()?.let { failure ->
            failures.drop(1).forEach(failure::addSuppressed)
            throw failure
        }
    }

    private fun remaining(deadline: Long): Long =
        (deadline - System.nanoTime()).also { if (it <= 0) throw TimeoutException("execution deadline expired") }

    /** Uses the library's pumps; exposes the output-wait phase to the cancellation regression. */
    private class CliStreams(out: OutputStream, err: OutputStream, input: InputStream?) :
        PumpStreamHandler(out, err, input) {
        fun reader(): Thread? = outputThread
    }

    /** The processes this run owns, and the state of their cleanup. */
    private class Owned(
        val cli: CliProcess,
        val pipes: Set<Long>,
        val descendants: MutableSet<ProcessHandle> = ConcurrentHashMap.newKeySet(),
        val escaped: MutableList<Long> = mutableListOf(),
    ) {
        var watcher: Thread? = null
        var cleanupAttempted: Boolean = false
        var cleanupFailure: Throwable? = null
    }

    private companion object {
        const val OUTPUT_LIMIT = 2 * 1024 * 1024
        const val POLL_INTERVAL_MILLIS = 50L
        const val FALLBACK_NOTE = "Linux session ownership unavailable; descendant tracking was used"
        val READ_GRACE_NANOS = TimeUnit.SECONDS.toNanos(10)
    }
}
