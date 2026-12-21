package com.singularity.todo.core.process

import org.zeroturnaround.exec.ProcessExecutor
import org.zeroturnaround.exec.listener.ProcessListener
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Finite JVM commands with zt-exec's concurrent stream pumps and execution deadline.
 * Owns the process itself. Linux session ownership is a separate responsibility.
 */
class StandardProcessRunner(private val outputLimit: Int = Int.MAX_VALUE, private val mergeError: Boolean = false) :
    ProcessRunner {
    override fun run(
        command: List<String>,
        timeout: Duration,
        workingDirectory: Path?,
        environment: Map<String, String>,
        stdin: String?,
    ): CommandResult {
        require(timeout.toMillis() > 0)
        checkInterruption()
        val stdout = ProcessOutputBuffer(outputLimit)
        val stderr = ProcessOutputBuffer(outputLimit)
        var child: ProcessHandle? = null
        val processExecutor =
            ProcessExecutor(command)
                .directory(workingDirectory?.toFile())
                .environment(environment)
                .redirectOutput(stdout)
                .redirectError(stderr)
                .redirectErrorStream(mergeError)
                .redirectInput(stdin?.byteInputStream())
                .exitValueAny()
                .timeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
                // zt-exec cancels its waiting worker asynchronously. The caller
                // releases the handle before returning the failure to its caller.
                .stopper(null)
                .addListener(
                    object : ProcessListener() {
                        override fun afterStart(
                            process: Process,
                            executor: ProcessExecutor,
                        ) {
                            child = process.toHandle()
                        }
                    },
                )
        val result =
            runCatching {
                processExecutor.execute().also { checkInterruption() }
            }.getOrElse { failure ->
                child?.let { handle ->
                    runCatching { stop(handle) }.onFailure(failure::addSuppressed)
                }
                throw if (failure is TimeoutException) {
                    val timedOut = ProcessTimeoutException(timeout, stdout.text(), stderr.text(), failure)
                    failure.suppressed.forEach(timedOut::addSuppressed)
                    timedOut
                } else {
                    failure
                }
            }
        val note =
            listOfNotNull(
                stdout.truncationNotice(),
                stderr.truncationNotice(),
            ).joinToString("\n").ifEmpty { null }
        return CommandResult(
            result.exitValue,
            stdout.text(includeNotice = false),
            stderr.text(includeNotice = false),
            note,
        )
    }

    private fun checkInterruption() {
        if (Thread.interrupted()) throw InterruptedException()
    }

    private fun stop(child: ProcessHandle) {
        if (!child.isAlive) return
        var interrupted = Thread.interrupted()
        try {
            child.destroyForcibly()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (child.isAlive) {
                val remaining = deadline - System.nanoTime()
                check(remaining > 0) { "process ${child.pid()} did not terminate" }
                try {
                    child.onExit().get(remaining, TimeUnit.NANOSECONDS)
                } catch (stopped: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}
