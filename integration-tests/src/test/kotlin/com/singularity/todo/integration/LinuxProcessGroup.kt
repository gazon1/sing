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
        val executor =
            ProcessExecutor()
                .directory(workingDirectory?.toFile())
                .environment(environment)
                .redirectErrorStream(mergeError)
                .streams(streams)
                .exitValueAny()
        val descendants = ConcurrentHashMap.newKeySet<ProcessHandle>()
        val cli = ProcessGroups.start(command, executor)
        var watcher: Thread? = null
        var cleanupAttempted = false
        var cleanupFailure: Throwable? = null
        var failureTimeout = timeout
        try {
            watcher = watchDescendants(cli, descendants)
            cli.process.onExit().get(remaining(deadline), TimeUnit.NANOSECONDS)
            cleanupAttempted = true
            cleanupFailure = runCatching { release(cli, descendants, watcher) }.exceptionOrNull()
            streams.reader()?.let(beforeOutputWait)
            val remaining = remaining(deadline)
            if (remaining > READ_GRACE_NANOS) failureTimeout = Duration.ofNanos(READ_GRACE_NANOS)
            val result = cli.future.get(minOf(remaining, READ_GRACE_NANOS), TimeUnit.NANOSECONDS)
            checkCompletion(result.exitValue, cleanupFailure)
            val note =
                listOfNotNull(
                    cleanupFailure?.message,
                    if (cli.group ==
                        null
                    ) {
                        "Linux session ownership unavailable; descendant tracking was used"
                    } else {
                        null
                    },
                ).joinToString("\n").ifEmpty { null }
            return CommandResult(result.exitValue, stdout.text(), stderr.text(), note)
        } catch (caught: Throwable) {
            val failure = if (caught is ExecutionException) caught.cause ?: caught else caught
            if (!cleanupAttempted) {
                runCatching { release(cli, descendants, watcher) }.onFailure(failure::addSuppressed)
            } else {
                cleanupFailure?.takeIf { it !== failure }?.let(failure::addSuppressed)
            }
            cli.future.cancel(true)
            throw if (failure is TimeoutException) {
                val timedOut = ProcessTimeoutException(failureTimeout, stdout.text(), stderr.text(), failure)
                failure.suppressed.forEach(timedOut::addSuppressed)
                timedOut
            } else {
                failure
            }
        } finally {
            watcher?.interrupt()
        }
    }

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
                    Thread.sleep(50)
                }
            } catch (stopped: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }, "supabase-cli-descendants").apply {
            isDaemon = true
            start()
        }

    private fun collectDescendants(
        cli: CliProcess,
        descendants: MutableSet<ProcessHandle>,
    ) {
        cli.process.descendants().forEach { child ->
            if (cli.group == null || ProcessGroups.sessionOf(child.pid()) != cli.group.session) {
                descendants.add(child)
            }
        }
    }

    private fun release(
        cli: CliProcess,
        descendants: MutableSet<ProcessHandle>,
        watcher: Thread?,
    ) {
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
        val failures =
            listOfNotNull(
                collectionFailure,
                sessionFailure,
                watcherFailure?.takeUnless { it is InterruptedException },
                nested.exceptionOrNull(),
                treeFailure,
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

    private companion object {
        const val OUTPUT_LIMIT = 2 * 1024 * 1024
        val READ_GRACE_NANOS = TimeUnit.SECONDS.toNanos(10)
    }
}
