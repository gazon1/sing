package com.singularity.todo.integration

import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration
import java.util.Collections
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
                    "${arguments.joinToString(" ")}\n${result.output}" +
                    result.note?.let { "\n$it" }.orEmpty(),
            )
        }
        return CliOutput(result.output + result.note?.let { "\n$it" }.orEmpty())
    }

    private fun execute(arguments: List<String>): CliResult {
        val command = listOf(binary.toString()) + arguments
        // The CLI is started as the leader of a session of its own, when the
        // platform can do that. A session is what makes the ownership of the
        // processes the CLI starts POSSIBLE: every process it starts carries
        // that session, so the kill of the session reaches the children that
        // were never seen — the child that started and whose parent was reaped
        // between two questions is still a member of the session.
        val cli = ProcessGroups.start(command)
        val process = cli.process
        val group = cli.group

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
        val pump = outputPump(process, collected)
        // The children the CLI starts that the kill of the session cannot
        // reach — the ones that detached themselves into a session of their
        // own. They are remembered while the CLI is alive, because a reaped
        // process has no children left to ask about.
        val descendants = Collections.synchronizedSet(mutableSetOf<ProcessHandle>())
        val watcher = descendantWatcher(process, descendants, group)
        pump.start()
        watcher.start()

        // Whether the CLI and everything it started are already gone.
        //
        // Every way out of this method has to leave nothing running: the
        // call owns the processes it starts, and a call that returns while
        // its CLI keeps running leaves a process on the machine that the
        // rest of the suite has to live with. So the cleanup is not the
        // timeout's business alone — it happens on every exit, and the flag
        // is what keeps it from happening twice.
        var treeGone = false
        try {
            val finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)
            if (!finished) {
                val cleanupFailure = terminate(process, descendants, group)
                treeGone = true
                timeoutFailure(command, collected, cleanupFailure, pump)
            }
            // The CLI is gone. Whatever it started and left behind is an
            // orphan, and an orphan that holds the output pipe keeps the
            // reader waiting for an EOF that is never going to come.
            val cleanupFailure = terminate(process, descendants, group)
            treeGone = true
            val note = finishReading(pump)
            val exitCode = process.exitValue()
            if (cleanupFailure != null && exitCode == 0) {
                // A CLI that succeeded and left its session behind is not a
                // successful call: the processes it started are still
                // running, and the next test runs on the same machine.
                //
                // The failure of the cleanup does NOT replace the verdict of
                // the CLI: it is raised only where the CLI has no verdict of
                // its own to report. A CLI that FAILED keeps its failure, and
                // the failure of the cleanup travels in the note of the
                // result — beside it and not over it.
                throw cleanupFailure
            }
            val notes =
                listOfNotNull(note, cleanupFailure?.message).joinToString("\n")
            return CliResult(
                exitCode,
                collected.text,
                command.joinToString(" "),
                notes.ifEmpty { null },
            )
        } catch (interrupted: InterruptedException) {
            // The caller was interrupted: the Gradle worker is going away,
            // the CI job was cancelled, the thread that ran the test was
            // asked to stop. The CLI does not care — it keeps applying
            // migrations to a database nobody is waiting for any more — so
            // the tree is killed here, before the interruption is handed
            // on.
            //
            // The interruption itself is the signal, and it is handed on as
            // it was received: the exception is rethrown, not wrapped and
            // not swallowed, and the interrupt status of the thread is left
            // as the platform left it — cleared, because the exception says
            // what happened.
            terminate(process, descendants, group)?.let { failure ->
                interrupted.addSuppressed(failure)
            }
            treeGone = true
            throw interrupted
        } finally {
            watcher.interrupt()
            if (!treeGone) {
                // A failure that is not an interruption — a failure to read
                // the output, a failure of the JVM itself — still leaves the
                // CLI running unless it is killed here.
                terminate(process, descendants, group)
            }
        }
    }

    /**
     * The failure of a CLI that did not finish in time.
     *
     * The failure names the deadline that actually fired and prints what the
     * CLI had printed until then. The reader is finished first — the output
     * that came after the deadline is part of the report — and a caller that
     * is interrupted while the reader finishes is interrupted in fact: the
     * cancellation travels on as it was received, and the timeout is kept as
     * its context.
     */
    private fun timeoutFailure(
        command: List<String>,
        collected: BoundedOutput,
        cleanupFailure: Throwable?,
        pump: Thread,
    ): Nothing {
        val header =
            "the Supabase CLI did not finish within ${describe(timeout)} " +
                "(${timeout.toMillis()} ms):\n" +
                "${command.joinToString(" ")}\n${collected.text}"
        val note =
            try {
                finishReading(pump)
            } catch (stopped: InterruptedException) {
                stopped.addSuppressed(IllegalStateException(header))
                throw stopped
            }
        val failure =
            IllegalStateException(
                if (note.isEmpty()) header else "$header\n$note",
            )
        cleanupFailure?.let { failure.addSuppressed(it) }
        throw failure
    }

    /**
     * The thread that reads what the CLI printed, while the wait goes on.
     *
     * It reads through a plain `InputStreamReader`, and nobody closes it from
     * another thread. A `BufferedReader` synchronises its reads and its close
     * on one lock, and a reader that is blocked in `read` HOLDS that lock — so
     * a close from another thread waits for the very read it is meant to
     * interrupt, and the wait it introduces is the one thing that has to be
     * bounded. There is no close from another thread here, and therefore no
     * lock to wait on: the reader ends when the stream ends, and the stream
     * ends when the last process holding it is gone.
     */
    private fun outputPump(
        process: Process,
        collected: BoundedOutput,
    ): Thread =
        Thread {
            try {
                val reader = InputStreamReader(process.inputStream, StandardCharsets.UTF_8)
                val chunk = CharArray(CHUNK)
                while (true) {
                    val read = reader.read(chunk)
                    if (read < 0) break
                    collected.append(String(chunk, 0, read))
                }
            } catch (ignored: IOException) {
                // The stream ended under the reader — the process was killed,
                // or the pipe was taken away. Either way the reading is over,
                // and what was read so far is what there is.
            } finally {
                // Closed HERE, in the thread that reads it: the thread that
                // holds the lock is the thread that releases it.
                runCatching { process.inputStream.close() }
            }
        }.apply {
            // A daemon: a reader that never ends must not keep the test JVM
            // alive after the test that started it is over.
            isDaemon = true
            name = "supabase-cli-output"
        }

    /**
     * Watches what the CLI starts, while the CLI is alive.
     *
     * With a session of its own, the kill of the session reaches everything
     * inside it, and the only children that have to be remembered are the ones
     * that LEFT it: a helper that detached itself into a session of its own is
     * not a member of the CLI's session and the kill cannot reach it.
     *
     * Without a session — a platform that cannot give one — the JVM can be
     * asked about the descendants of a process only while that process is
     * alive; once it is reaped, the list is empty and the children it left are
     * orphans the JVM cannot name. The list is taken while the CLI runs, and
     * the handles are kept — a handle knows whether the process it names is
     * still alive, and a handle that names a process that has died never
     * names the process that took its number.
     */
    private fun descendantWatcher(
        process: Process,
        descendants: MutableSet<ProcessHandle>,
        group: ProcessGroup?,
    ): Thread =
        Thread {
            while (!Thread.currentThread().isInterrupted) {
                collectDescendants(process, descendants, group)
                try {
                    Thread.sleep(WATCH_INTERVAL_MILLIS)
                } catch (stopped: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }.apply {
            isDaemon = true
            name = "supabase-cli-descendants"
        }

    /**
     * The children that have to be killed by name.
     *
     * With a session of its own, the CLI's children are in that session and
     * the kill of the session reaches them. What the kill cannot reach is a
     * child that carries a session of its own — a helper that detached
     * itself — and those are the ones collected here: a direct child of the
     * CLI whose session is not the CLI's session.
     *
     * Without a session, the question is the only way to the children, and
     * the answer is the descendants the JVM can be asked about.
     */
    private fun collectDescendants(
        process: Process,
        descendants: MutableSet<ProcessHandle>,
        group: ProcessGroup?,
    ) {
        runCatching {
            if (group == null) {
                process.descendants().forEach { descendant -> descendants.add(descendant) }
                return@runCatching
            }
            process.children().forEach { child ->
                val session = ProcessGroups.sessionOf(child.pid())
                if (session != null && session != group.session) {
                    descendants.add(child)
                }
            }
        }
    }

    /**
     * Ends the reading, in a bounded time.
     *
     * The process is gone, but the reader can still be waiting: a child the
     * CLI started may be holding the pipe open. The wait for the reader is
     * therefore bounded — and when the bound is reached the reader is LEFT
     * ALONE, because interrupting it from here would mean closing a stream a
     * blocked read is holding, which waits for the lock that read holds. The
     * reader is a daemon thread: it cannot keep the test JVM alive, and the
     * caller is told that the output was cut short.
     *
     * The wait is NOT allowed to swallow an interruption. The caller that is
     * interrupted here was cancelled, and a cancellation that is swallowed
     * here comes back as a successful result — the call would report that the
     * CLI finished while the operation that started it was being cancelled.
     * The interruption travels on, and the cleanup of the processes the call
     * owns happens on the way out.
     */
    private fun finishReading(pump: Thread): String {
        beforeOutputWait(pump)
        pump.join(READ_GRACE_MILLIS)
        // Joining an already completed reader can return with the interrupt
        // status still set, for example after cancellation during cleanup.
        if (Thread.interrupted()) throw InterruptedException()
        if (!pump.isAlive) return ""
        return "the CLI's output reader did not finish within $READ_GRACE_MILLIS ms — " +
            "something the CLI started is still holding its output open, and the " +
            "output above is what was read until then."
    }

    /**
     * Kills the CLI, and everything it started.
     *
     * The kill is a request, and the process may take a moment to honour it,
     * so the wait for the death is bounded as well: a process that refuses
     * to die cannot hold the test either. The session the CLI owns is killed
     * first — everything it started is in it, including the children that
     * were never seen. The children that LEFT the session are killed too, by
     * name: a child that detached itself is a process the test cannot account
     * for.
     *
     * The kill of the session is a QUESTION, and the question has an answer:
     * the kill either released the session or it did not. A session that was
     * not released is a set of processes that are still running, and a caller
     * that went on as if the session were gone would leave them behind for
     * the next test on the same machine. So the answer is checked, and a
     * session that survived is reported — with the number of the session in
     * the report, because the number is what names the processes that are
     * still there.
     *
     * The report is raised AFTER the rest of the cleanup: the processes that
     * are still alive are killed first, and a failure of the cleanup that
     * stopped the cleanup would be a worse leak than the one it reported.
     */
    private fun kill(
        process: Process,
        descendants: MutableSet<ProcessHandle>,
        group: ProcessGroup?,
    ) {
        var interrupted = false
        // The children that have to be killed by name are collected BEFORE
        // the kill: after the kill the CLI is gone, and a gone process has no
        // children left to ask about.
        collectDescendants(process, descendants, group)
        // A snapshot: the watcher is still adding to the set, and iterating a
        // set that is being written to is a ConcurrentModificationException
        // waiting for the wrong moment.
        val known = synchronized(descendants) { descendants.toList() }
        // The session of the CLI: every process the CLI started is in it, so
        // one kill reaches the children that were never seen — the child that
        // was born between two questions, and the child whose parent was
        // reaped before the next one.
        val sessionFailure =
            group?.let { owned ->
                val released =
                    ProcessGroups.killSession(owned.session, KILL_GRACE_SECONDS * 1000L)
                if (released) {
                    null
                } else {
                    IllegalStateException(
                        "the session ${owned.session} of the Supabase CLI was not released: the " +
                            "processes that carry it are still running after " +
                            "$KILL_GRACE_SECONDS s",
                    )
                }
            }
        known.filter { it.isAlive }.forEach { runCatching { it.destroyForcibly() } }
        runCatching { process.destroyForcibly() }
        try {
            process.waitFor(KILL_GRACE_SECONDS, TimeUnit.SECONDS)
        } catch (stopped: InterruptedException) {
            // The kill was requested while the thread was interrupted. The
            // request is already sent — the process is on its way to die —
            // and the interruption is remembered and handed back.
            interrupted = true
        }
        // The children get the same grace period: a child that is still alive
        // after it is a child the test cannot account for.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(KILL_GRACE_SECONDS)
        while (System.nanoTime() < deadline && known.any { it.isAlive }) {
            try {
                Thread.sleep(50)
            } catch (stopped: InterruptedException) {
                interrupted = true
                break
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt()
        }
        sessionFailure?.let { throw it }
    }

    /**
     * Ends the CLI and everything it started, in a bounded time, and without
     * letting an interruption stop it.
     *
     * The cleanup runs on a thread that may be interrupted: the Gradle
     * worker is going away, the CI job was cancelled. A cleanup that gives
     * up at the first interruption leaves the CLI running — which is exactly
     * the state the interruption was meant to end. So the interrupt status is
     * cleared for the duration of the cleanup and restored afterwards, the
     * cleanup itself is bounded, and a failure of the cleanup is never
     * allowed to replace the failure that caused it.
     */
    private fun terminate(
        process: Process,
        descendants: MutableSet<ProcessHandle>,
        group: ProcessGroup?,
    ): Throwable? {
        val interrupted = Thread.interrupted()
        try {
            return runCatching { kill(process, descendants, group) }.exceptionOrNull()
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /** A duration as a sentence: "10 minutes", "5 seconds". */
    private fun describe(duration: Duration): String =
        when {
            duration.toMinutes() >= 1 -> "${duration.toMinutes()} minutes"
            duration.toSeconds() >= 1 -> "${duration.toSeconds()} seconds"
            else -> "${duration.toMillis()} milliseconds"
        }

    private companion object {
        /** How long the reader is given to finish. */
        const val READ_GRACE_MILLIS = 10_000L

        /** How long a killed process is given to die. */
        const val KILL_GRACE_SECONDS = 30L

        /** How often the children of the CLI are counted. */
        const val WATCH_INTERVAL_MILLIS = 50L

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
                        append(
                            "\n… output truncated: $dropped more characters were printed and " +
                                "are not shown (the limit is $limit characters) …\n",
                        )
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
class CliResult(
    val exitCode: Int,
    val output: String,
    val command: String,
    /** What the supervision had to say about the run itself, if anything. */
    val note: String? = null,
) {
    override fun toString(): String = "exit code $exitCode from `$command`\n$output" + note?.let { "\n$it" }.orEmpty()
}
