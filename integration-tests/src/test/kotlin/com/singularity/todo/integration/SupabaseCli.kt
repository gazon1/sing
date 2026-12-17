package com.singularity.todo.integration

import java.io.BufferedReader
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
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
class SupabaseCli(private val binary: Path, private val timeout: Duration = Duration.ofMinutes(10)) {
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
                // One stream, one order: the CLI's progress and its error
                // messages arrive in the order they were written, and a
                // diagnosis that interleaves them wrongly is a diagnosis
                // nobody can read.
                .redirectErrorStream(true)
                .start()

        // The output is read on its OWN thread, and the wait for the process
        // does not depend on it.
        //
        // The order of the two matters, and it is the whole defect: a read
        // that happens BEFORE the wait turns the timeout into a decoration.
        // The read waits for the stream to end, and the stream ends when the
        // process ends — so a CLI that hangs while holding its output open
        // never reaches the wait, the ten minutes the timeout claims to
        // allow are never enforced, and the test hangs where it was supposed
        // to fail. The read and the wait have to be independent, and only
        // then can the timeout kill what it is there to kill.
        val collected = BoundedOutput()
        val reader = process.inputStream.bufferedReader()
        val pump = outputPump(reader, collected)
        pump.start()

        val finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)
        if (!finished) {
            kill(process)
            finishReading(pump, reader)
            error(
                "the Supabase CLI did not finish within ${describe(timeout)}:\n" +
                    "${command.joinToString(" ")}\n${collected.text}",
            )
        }
        finishReading(pump, reader)
        val exitCode = process.exitValue()
        return CliResult(exitCode, collected.text, command.joinToString(" "))
    }

    /** The thread that reads what the CLI printed, while the wait goes on. */
    private fun outputPump(
        reader: BufferedReader,
        collected: BoundedOutput,
    ): Thread =
        Thread {
            try {
                val chunk = CharArray(CHUNK)
                while (true) {
                    val read = reader.read(chunk)
                    if (read < 0) break
                    collected.append(String(chunk, 0, read))
                }
            } catch (ignored: IOException) {
                // The stream was closed under the reader — the process was
                // killed, or the pipe was taken away. Either way the reading
                // is over, and what was read so far is what there is.
            } finally {
                runCatching { reader.close() }
            }
        }.apply {
            // A daemon: a reader that never ends must not keep the test JVM
            // alive after the test that started it is over.
            isDaemon = true
            name = "supabase-cli-output"
        }

    /**
     * Ends the reading, in a bounded time.
     *
     * The process is gone, but the reader can still be waiting: a child the
     * CLI started may be holding the pipe open. The wait for the reader is
     * therefore bounded, and when the bound is reached the stream is taken
     * from the reader — closing it ends the read — and the reader is given
     * one more moment to notice.
     */
    private fun finishReading(
        pump: Thread,
        reader: BufferedReader,
    ) {
        pump.join(READ_GRACE_MILLIS)
        if (!pump.isAlive) return
        runCatching { reader.close() }
        pump.join(READ_GRACE_MILLIS)
    }

    /**
     * Kills the CLI, and everything it started.
     *
     * The kill is a request, and the process may take a moment to honour it,
     * so the wait for the death is bounded as well: a process that refuses
     * to die cannot hold the test either. The children are killed too — a
     * child that outlives the process that spawned it is a process the test
     * cannot account for.
     */
    private fun kill(process: Process) {
        runCatching { process.descendants().forEach { it.destroyForcibly() } }
        process.destroyForcibly()
        process.waitFor(KILL_GRACE_SECONDS, TimeUnit.SECONDS)
    }

    /** A duration as a sentence: "10 minutes", "5 seconds". */
    private fun describe(duration: Duration): String =
        when {
            duration.toMinutes() >= 1 -> "${duration.toMinutes()} minutes"
            duration.toSeconds() >= 1 -> "${duration.toSeconds()} seconds"
            else -> "${duration.toMillis()} milliseconds"
        }

    private companion object {
        /** How long the reader is given to finish, and how long it is given to notice. */
        const val READ_GRACE_MILLIS = 10_000L

        /** How long a killed process is given to die. */
        const val KILL_GRACE_SECONDS = 30L

        /** How much is read at a time. */
        const val CHUNK = 4096
    }
}

/**
 * What the CLI printed, with a ceiling.
 *
 * A CLI that prints without end would fill the heap of the test JVM, and a
 * test JVM that runs out of heap reports a failure that says nothing about
 * the CLI. The output is therefore kept up to a limit, and the fact that it
 * was cut is part of the result — a silent truncation would read as a CLI
 * that printed less than it did.
 */
private class BoundedOutput(private val limit: Int = LIMIT) {
    private val buffer = StringBuilder()
    private var dropped = 0

    /** Adds what was read. What does not fit is counted, not kept. */
    @Synchronized
    fun append(text: String) {
        val room = limit - buffer.length
        if (room <= 0) {
            dropped += text.length
            return
        }
        if (text.length <= room) {
            buffer.append(text)
            return
        }
        buffer.append(text, 0, room)
        dropped += text.length - room
    }

    /** What was kept, and what was not. */
    val text: String
        get() =
            synchronized(this) {
                buildString {
                    append(buffer)
                    if (dropped > 0) {
                        append("\n… $dropped more characters were printed and are not shown …\n")
                    }
                }
            }

    private companion object {
        /** Two megabytes: enough for any diagnosis, not enough to hurt. */
        const val LIMIT = 1 shl 21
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
