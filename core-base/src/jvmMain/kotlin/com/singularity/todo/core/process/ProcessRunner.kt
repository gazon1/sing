package com.singularity.todo.core.process

import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeoutException

/** Runs a finite command. A nonzero exit is a result; start failure, timeout and interruption are exceptions. */
interface ProcessRunner {
    @Throws(IOException::class, TimeoutException::class, InterruptedException::class)
    fun run(
        command: List<String>,
        timeout: Duration,
        workingDirectory: Path? = null,
        environment: Map<String, String> = emptyMap(),
        stdin: String? = null,
    ): CommandResult
}

data class CommandResult(val exitCode: Int, val stdout: String, val stderr: String, val note: String? = null)

/** Output collected before the execution deadline, useful even when the command could not finish. */
class ProcessTimeoutException(val timeout: Duration, val stdout: String, val stderr: String, cause: TimeoutException) :
    TimeoutException("the command did not finish within ${timeout.toMillis()} ms") {
    init {
        initCause(cause)
    }
}
