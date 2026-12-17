package com.singularity.todo.integration

import java.nio.file.Path
import java.util.concurrent.TimeUnit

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
class SupabaseCli(private val binary: Path) {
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
                    "${arguments.joinToString(" ")}\n${result.output}",
            )
        }
        return CliOutput(result.output)
    }

    private fun execute(arguments: List<String>): CliResult {
        val command = listOf(binary.toString()) + arguments
        val process =
            ProcessBuilder(command)
                .redirectErrorStream(true)
                .start()
        val output = process.inputStream.bufferedReader().readText()
        val finished = process.waitFor(10, TimeUnit.MINUTES)
        if (!finished) {
            process.destroyForcibly()
            error(
                "the Supabase CLI did not finish within ten minutes:\n" +
                    "${command.joinToString(" ")}\n$output",
            )
        }
        val exitCode = process.exitValue()
        return CliResult(exitCode, output, command.joinToString(" "))
    }
}

/** What the CLI printed. The tests assert on the database, not on this. */
class CliOutput(val text: String) {
    override fun toString(): String = text
}

/** What the CLI did: its exit code and everything it printed. */
class CliResult(val exitCode: Int, val output: String, val command: String) {
    override fun toString(): String = "exit code $exitCode from `$command`\n$output"
}
