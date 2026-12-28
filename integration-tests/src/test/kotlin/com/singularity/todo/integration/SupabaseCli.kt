package com.singularity.todo.integration

import com.singularity.todo.core.process.ProcessTimeoutException
import java.net.URI
import java.nio.file.Path
import java.time.Duration

/**
 * The Supabase CLI — the tool that applies the migrations.
 *
 * The tests do not apply SQL themselves. They ask the CLI to do what it does
 * everywhere else: reset the database to the migrations, apply the pending
 * ones, repair the history table. A test that ran the SQL by hand would be
 * checking a second migration runner, and the runner would be the thing under
 * test rather than the migrations.
 *
 * Every invocation keeps its output. A failure that says only "exit code 1"
 * is a failure nobody can act on; the output of the CLI names the statement
 * that failed, and the statement is the finding.
 */
class SupabaseCli internal constructor(
    private val binary: Path,
    private val timeout: Duration,
    private val beforeOutputWait: (Thread) -> Unit,
) {
    constructor(binary: Path, timeout: Duration = Duration.ofMinutes(10)) : this(binary, timeout, {})

    /**
     * `supabase db reset` — drops everything the migrations own and applies
     * the whole chain again. This is the clean install.
     */
    fun reset(
        databaseUrl: String,
        workdir: Path,
    ): CliOutput =
        run(
            listOf(
                "db",
                "reset",
                "--db-url",
                databaseUrl,
                "--workdir",
                workdir.toString(),
                "--no-seed",
                "--yes",
            ),
        )

    /**
     * `supabase migration up`, and the CLI's verdict instead of an exception.
     *
     * A test that expects the CLI to FAIL needs the failure as a value: an
     * exception that is thrown by the helper and caught by the test is a
     * failure in the making, and the exit code and the output are the
     * evidence.
     */
    fun migrationUpAllowingFailure(
        databaseUrl: String,
        workdir: Path,
    ): CliResult =
        execute(
            listOf(
                "migration",
                "up",
                "--db-url",
                databaseUrl,
                "--workdir",
                workdir.toString(),
                "--include-all",
            ),
        )

    /**
     * `supabase migration up` — applies the migrations the history table does
     * not know about yet. This is the upgrade.
     */
    fun migrationUp(
        databaseUrl: String,
        workdir: Path,
    ): CliOutput =
        run(
            listOf(
                "migration",
                "up",
                "--db-url",
                databaseUrl,
                "--workdir",
                workdir.toString(),
                "--include-all",
            ),
        )

    /**
     * `supabase migration repair --status reverted` — takes a migration out of
     * the history table, so that it is pending again and `migration up`
     * applies it. This is how a repaired migration file reaches a database
     * that has already seen the file: the file is applied again, by the same
     * tool, from the same place.
     */
    fun repairReverted(
        databaseUrl: String,
        workdir: Path,
        version: String,
    ): CliOutput =
        run(
            listOf(
                "migration",
                "repair",
                "--db-url",
                databaseUrl,
                "--workdir",
                workdir.toString(),
                "--status",
                "reverted",
                version,
            ),
        )

    private fun run(arguments: List<String>): CliOutput {
        val result = execute(arguments)
        if (result.exitCode != 0) {
            error(
                "the Supabase CLI failed with exit code ${result.exitCode}:\n" +
                    "${result.command}\n${result.output}" +
                    result.note?.let { "\n$it" }.orEmpty(),
            )
        }
        return CliOutput(result.output + result.note?.let { "\n$it" }.orEmpty())
    }

    private fun execute(arguments: List<String>): CliResult {
        val command = listOf(binary.toString()) + arguments
        val endpoint = URI(arguments[arguments.indexOf("--db-url") + 1])
        val passwords =
            listOfNotNull(endpoint.userInfo, endpoint.rawUserInfo)
                .map { it.substringAfter(':', "") }
                .filter(String::isNotEmpty)
                .distinct()

        fun redact(text: String): String =
            passwords.fold(text) { output, password -> output.replace(password, "[redacted]") }
        val display = redact(command.joinToString(" "))
        val result =
            try {
                LinuxProcessGroup(mergeError = true, beforeOutputWait = beforeOutputWait).run(command, timeout)
            } catch (failure: ProcessTimeoutException) {
                val limit = failure.timeout
                val error =
                    IllegalStateException(
                        "the Supabase CLI did not finish within ${describe(limit)} (${limit.toMillis()} ms):\n" +
                            "$display\n${redact(failure.stdout + failure.stderr)}",
                        failure,
                    )
                failure.suppressed.forEach(error::addSuppressed)
                throw error
            }
        return CliResult(result.exitCode, redact(result.stdout + result.stderr), display, result.note?.let(::redact))
    }

    private fun describe(duration: Duration): String =
        when {
            duration.toMinutes() >= 1 -> "${duration.toMinutes()} minutes"
            duration.toSeconds() >= 1 -> "${duration.toSeconds()} seconds"
            else -> "${duration.toMillis()} milliseconds"
        }
}

/** What the CLI printed. The tests assert on the database, not on this. */
class CliOutput(val text: String) {
    override fun toString(): String = text
}

/** What the CLI did: its exit code and everything it printed. */
class CliResult(
    val exitCode: Int,
    val output: String,
    val command: String,
    /** What the supervision had to say about the run itself, if anything. */
    val note: String? = null,
) {
    override fun toString(): String = "exit code $exitCode from `$command`\n$output" + note?.let { "\n$it" }.orEmpty()
}
