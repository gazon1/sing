package com.singularity.todo.persistence

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The desktop client: the data the account committed is there after the app is closed and started again.
 *
 * ## What this is about
 *
 * The personal-use readiness contract says that an acknowledged save survives a
 * restart: the person closes the app, opens it again, and the work they saved is
 * still there — the tasks, the notes, the projects, and the relations between
 * them. Nothing in the unit tests said so. They wrote a row and read it back
 * through the same connection, which proves that Room can write a row, not that
 * the file the application opens on the next start holds it.
 *
 * ## What a restart is here
 *
 * A restart is the death of a process. The proof therefore runs in **two JVM
 * processes**: the first one starts the application, commits the profile and
 * goes away; the second one starts the application again, against the same
 * application data directory, and reads the profile back.
 *
 * Opening the database twice inside one JVM would prove something weaker. The
 * second open would find the very objects the first one left behind — the same
 * class loader, the same connection pool, the same process — so it would show
 * that Room can close a file and open it again, and nothing about what a restart
 * of the application does to the data.
 *
 * The two processes share nothing but the directory: no object, no connection,
 * no DI container crosses the process boundary. The parent waits for the first
 * process to be gone before it starts the second one, and it checks that the
 * first process really is gone (`ProcessHandle`), so the second start cannot be
 * a continuation of the first.
 *
 * ## What is production here
 *
 * The database is the desktop app's own: the platform module of the application,
 * rooted at a temporary directory instead of the user's home. The file therefore
 * sits where the application puts it (<root>/.singularity-todo/singularity-todo.db),
 * and it is built by the production factory with the production migrations. The
 * repositories are the production repositories too, writing through the production
 * unit of work.
 *
 * What is faked is the environment around them: the identity of the profile (a
 * fake current user) and the sync transport (a fake sync repository — the remote
 * side of a write is not what this test is about). The durable side of a write —
 * the database, the transaction, the file — is the real one.
 *
 * ## What is not claimed
 *
 * An editor draft is not a committed save: the draft store keeps what is being
 * typed, and its lifecycle is its own contract. This test says nothing about it,
 * and it does not need to — the rows it writes are rows the application
 * acknowledged as saved.
 */
@Tag("slow")
@Tag("slow:data")
class CommittedDataSurvivesRestartTest {
    /**
     * The workspace of the proof: the application data directory and the pid files.
     *
     * It is a temporary directory, so the proof never reads, writes or deletes anything
     * under the developer's real home. JUnit removes it after the test; a failure of the
     * cleanup is reported next to the failure of the test, not instead of it.
     */
    @TempDir
    lateinit var workspace: File

    /** The application data directory, standing in for the user's home. */
    private val applicationRoot: File
        get() = File(workspace, "application")

    @Test
    fun `the data the account committed is there after the app is closed and started again`() {
        // The first launch: the person works, and the application goes away.
        val writer = startChild(Phase.WRITE)
        assertTrue(
            writer.succeeded,
            "the first start of the application must commit the profile:\n${writer.output}",
        )
        val writerPid =
            assertNotNull(
                writer.pid,
                "the first process must record its pid, or the proof cannot tell the two starts apart",
            )
        assertFalse(
            isAlive(writerPid),
            "the first process must be gone before the second one starts",
        )
        assertFalse(
            File(applicationRoot, ".singularity-todo/singularity-todo.db-wal").exists(),
            "the first process must close the database, so the write-ahead log is checkpointed " +
                "into the file the next start reads",
        )

        // The second launch: the person comes back, and the application starts anew.
        val reader = startChild(Phase.READ)
        assertTrue(
            reader.succeeded,
            "the second start of the application must find the profile:\n${reader.output}",
        )
        val readerPid =
            assertNotNull(
                reader.pid,
                "the second process must record its pid, or the proof cannot tell the two starts apart",
            )
        assertNotEquals(
            writerPid,
            readerPid,
            "the two starts must be two processes, not two objects in one",
        )
    }

    /**
     * A database that cannot be read is reported — not replaced by an empty account.
     *
     * The failure mode this guards is the quiet one: the application cannot open the
     * file, falls back to a fresh database, and shows an account with nothing in it.
     * The person sees an empty application and concludes that their work is gone.
     * The startup must surface the failure instead, and it must leave the file alone:
     * the file that cannot be read may be the only copy of the data.
     */
    @Test
    fun `a database that cannot be read is reported, not replaced by an empty account`() {
        val writer = startChild(Phase.WRITE)
        assertTrue(
            writer.succeeded,
            "the first start of the application must commit the profile:\n${writer.output}",
        )

        val databaseFile = File(applicationRoot, ".singularity-todo/singularity-todo.db")
        assertTrue(
            databaseFile.isFile,
            "the desktop app must keep its database in the application data directory, " +
                "not somewhere a restart would not find it",
        )
        databaseFile.writeText(CORRUPT_CONTENT)

        // The second launch: the application cannot read what it finds, and says so.
        val reader = startChild(Phase.READ)
        assertFalse(
            reader.succeeded,
            "an unreadable database must be reported; an empty account is not a recovery:\n${reader.output}",
        )
        assertTrue(
            mentionsTheDatabase(reader.output),
            "the failure must be about the database the application could not read:\n${reader.output}",
        )
        assertTrue(
            databaseFile.isFile,
            "the unreadable file must be left alone — it may be the only copy of the data",
        )
        assertEquals(
            CORRUPT_CONTENT,
            databaseFile.readText(),
            "the unreadable file must not be replaced by an empty database",
        )
    }

    // ─── the child process ────────────────────────────────────────────────────

    /**
     * One start of the application, in a process of its own.
     *
     * The child is a plain JVM: the JDK's own `java` binary, this module's test runtime
     * classpath, and the entry point of [DesktopRestartProofChild]. No library of process
     * supervision is involved — the JDK starts the process, and the parent waits for it.
     *
     * The child is told the application data directory and nothing else: it cannot share
     * an object, a connection or a DI container with this process, because there is no
     * channel but the command line.
     */
    private fun startChild(phase: Phase): ChildOutcome {
        val pidFile = File(workspace, "${phase.argument}.pid")
        val command =
            listOf(
                "${System.getProperty("java.home")}/bin/java",
                "-cp",
                System.getProperty("java.class.path"),
                CHILD_MAIN_CLASS,
                phase.argument,
                applicationRoot.absolutePath,
                pidFile.absolutePath,
            )
        val process =
            try {
                ProcessBuilder(command).redirectErrorStream(true).start()
            } catch (failure: Exception) {
                fail(
                    "the ${phase.argument} process of the desktop restart proof could not be " +
                        "started: ${failure.message}",
                )
            }

        // The child's own words: they are the diagnostics the parent reports.
        val output = StringBuilder()
        val reader =
            Thread {
                process.inputStream.bufferedReader().forEachLine { line -> output.appendLine(line) }
            }
        reader.isDaemon = true
        reader.start()

        val finished = process.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            reader.join(READER_JOIN_MILLIS)
            fail(
                "the ${phase.argument} process of the desktop restart proof did not finish " +
                    "within $PROCESS_TIMEOUT_SECONDS seconds:\n$output",
            )
        }
        reader.join(READER_JOIN_MILLIS)

        val pid =
            pidFile
                .takeIf { it.isFile }
                ?.readText()
                ?.trim()
                ?.toLongOrNull()
        return ChildOutcome(process.exitValue(), output.toString(), pid)
    }

    /** What the child of the proof did, and what it said about it. */
    private class ChildOutcome(val exitCode: Int, val output: String, val pid: Long?) {
        /** The phase succeeded: the child said so, and it said it with its own marker. */
        val succeeded: Boolean
            get() = exitCode == 0 && output.contains(SUCCESS_MARKER)
    }

    /** The two starts of the application, one process each. */
    private enum class Phase(val argument: String) {
        WRITE("write"),
        READ("read"),
    }

    /** Whether the process of that id is still running. */
    private fun isAlive(pid: Long?): Boolean = pid != null && ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    /** Whether the child said that the failure was about the database it could not read. */
    private fun mentionsTheDatabase(output: String): Boolean {
        val words = output.lowercase()
        return words.contains("database") || words.contains("sqlite") || words.contains("singularity-todo.db")
    }

    private companion object {
        /** The entry point of the child process. */
        const val CHILD_MAIN_CLASS: String = "com.singularity.todo.persistence.DesktopRestartProofChildKt"

        /** How long a child may take before the parent calls it a failure. */
        const val PROCESS_TIMEOUT_SECONDS: Long = 300

        /** How long the parent waits for the reader of the child's output. */
        const val READER_JOIN_MILLIS: Long = 5_000

        /** What a database file that cannot be read holds. */
        const val CORRUPT_CONTENT: String = "this file is not a database"
    }
}
