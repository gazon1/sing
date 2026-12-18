package com.singularity.todo.integration

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

/**
 * The session the CLI owns, and the processes in it.
 *
 * The JVM can enumerate the descendants of a process only while that process
 * is alive, and it can enumerate them only by asking. A child that starts
 * between two questions is a child nobody asked about, and once its parent
 * is reaped the JVM has no way to name it: the list of the descendants of a
 * dead process is empty. A supervision that polls for the children of the CLI
 * therefore has a hole in it, and the hole is exactly the case that matters —
 * a helper that the CLI starts and leaves behind.
 *
 * The way out is not a better question but a different ownership: the CLI is
 * started as the leader of a session of its own, and everything it starts
 * inherits that session. A session is not a list that has to be collected —
 * it is a property every process carries — so a child that was never seen is
 * still a member of the session, and the kill of the session reaches it.
 *
 * This is Linux (`setsid`, `/proc`), and where the platform cannot say which
 * session a process is in, the contract is weaker and says so: the fallback
 * is the polled list of descendants, and it is the older contract.
 */
internal object ProcessGroups {
    /**
     * Whether this platform can own the group of processes the CLI starts.
     *
     * Where it cannot, the supervision falls back to asking the JVM for the
     * descendants of the CLI, and the guarantee is the weaker one that the
     * asking allows.
     */
    val supported: Boolean
        get() = launcher != null && Files.isDirectory(PROC_ROOT)

    /** The program that starts a session leader, when the platform has one. */
    private val launcher: Path? by lazy { findLauncher() }

    /**
     * Starts the CLI, in a session of its own when the platform allows it.
     *
     * The session is created by `setsid`, which EXECUTES the program it is
     * given when the caller is not a process group leader — and a child of the
     * JVM never is one, so the program the JVM started is the program that
     * leads the session, and the handle the JVM holds is the handle of the
     * session leader.
     */
    fun start(command: List<String>): CliProcess {
        val sessionLauncher = launcher
        val marker =
            if (sessionLauncher != null && Files.isDirectory(PROC_ROOT)) {
                createMarker()
            } else {
                null
            }
        if (sessionLauncher == null || marker == null) {
            return CliProcess(startProcess(command), null)
        }
        try {
            // The wrapper writes the number of the session leader and then
            // BECOMES the CLI: `exec` keeps the number, so the number the
            // wrapper wrote is the number of the CLI, and the session it
            // leads is the session of that number.
            //
            // The wrapper exists because the session cannot be READ from the
            // outside: the JVM can look at the process of the CLI as soon as
            // the fork is over, and at that moment the session has not been
            // created yet — the child has not called `setsid` yet. Asking
            // then gives an answer that is not the truth, and a CLI that
            // exits at once is gone before a later question would find it.
            val process =
                startProcess(
                    listOf(
                        sessionLauncher.toString(),
                        "sh",
                        "-c",
                        WRAPPER,
                        "sh",
                        marker.toString(),
                    ) + command,
                )
            return CliProcess(process, ownedSession(marker, process.pid()))
        } finally {
            deleteQuietly(marker)
        }
    }

    /** Starts a program, with its output and its errors in one stream. */
    private fun startProcess(command: List<String>): Process =
        ProcessBuilder(command)
            // One stream, one order: what the CLI wrote and what it complained
            // about arrive in the order they were written, and a diagnosis
            // that interleaves them wrongly is a diagnosis nobody can read.
            .redirectErrorStream(true)
            .start()

    /**
     * The session this process leads, when it leads one.
     *
     * The number of a session leader IS the number of its session. A number
     * that is not the number of the CLI means that something else wrote the
     * marker, and a session that is not the CLI's own is a session whose
     * members are not the CLI's children — and a kill must never reach those.
     */
    private fun ownedSession(
        marker: Path,
        pid: Long,
    ): ProcessGroup? {
        val session = readSession(marker)
        return when {
            session == null -> null
            session != pid -> null
            session == ownSessionId() -> null
            else -> ProcessGroup(pgid = session, session = session)
        }
    }

    /** The number the wrapper wrote, when it wrote one. */
    private fun readSession(marker: Path): Long? {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SESSION_WAIT_SECONDS)
        var written: Long? = null
        while (written == null && System.nanoTime() < deadline) {
            written = runCatching { Files.readString(marker).trim().toLongOrNull() }.getOrNull()
            if (written == null) {
                try {
                    Thread.sleep(1)
                } catch (stopped: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        return written
    }

    /**
     * Kills everything in the session, in bounded time.
     *
     * The members are read from `/proc` — every process that carries the
     * session is a member of it, whether or not anybody ever saw it. The kill
     * is repeated until the session is empty or the deadline passes, because
     * a process that is starting while the first kill travels is a process
     * the first kill misses.
     */
    fun killSession(
        session: Long,
        graceMillis: Long,
    ): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(graceMillis)
        var interrupted = false
        while (!interrupted && System.nanoTime() < deadline) {
            val members = membersOfSession(session)
            if (members.none { it.isAlive }) break
            members.forEach { member -> kill(member) }
            try {
                Thread.sleep(50)
            } catch (stopped: InterruptedException) {
                interrupted = true
                Thread.currentThread().interrupt()
            }
        }
        return membersOfSession(session).none { it.isAlive }
    }

    /**
     * The members of a session: the processes that carry it.
     *
     * Every process of the machine is asked, and the ones that answer with
     * this session are the session. A child that escaped the session is not
     * among them — it carries a session of its own — and it is named by the
     * supervision instead.
     */
    private fun membersOfSession(session: Long): List<ProcessHandle> {
        val members = mutableListOf<ProcessHandle>()
        val entries = PROC_ROOT.toFile().listFiles() ?: return members
        entries.forEach { entry ->
            val pid = entry.name.toLongOrNull() ?: return@forEach
            val stat = statOf(pid) ?: return@forEach
            if (stat.session != session) return@forEach
            ProcessHandle.of(pid).ifPresent { handle -> members.add(handle) }
        }
        return members
    }

    /**
     * The session a process is in, when the platform can say.
     *
     * A process that left the session of the CLI — a helper that detached
     * itself — is the one thing the kill of the session cannot reach, and it
     * is found by asking which session it is in.
     */
    fun sessionOf(pid: Long): Long? = statOf(pid)?.session

    /** The session this JVM is in. A kill must never reach it. */
    fun ownSessionId(): Long? = statOf(ProcessHandle.current().pid())?.session

    /**
     * The group and the session of a process, as `/proc` reports them.
     *
     * The name of the process is in brackets and it may contain brackets, so
     * the fields are read after the LAST one — what follows is the state,
     * the parent, the group and the session.
     */
    private fun statOf(pid: Long): ProcStat? {
        val text = readStat(pid) ?: return null
        val fields =
            text
                .substringAfterLast(')')
                .trim()
                .split(' ')
                .filter { field -> field.isNotEmpty() }
        val pgid = fields.getOrNull(2)?.toLongOrNull()
        val session = fields.getOrNull(3)?.toLongOrNull()
        return if (pgid != null && session != null) ProcStat(pgid = pgid, session = session) else null
    }

    /** The stat line of a process, when the platform has one. */
    private fun readStat(pid: Long): String? =
        try {
            Files.readString(PROC_ROOT.resolve(pid.toString()).resolve("stat"))
        } catch (ignored: IOException) {
            // A process that is gone has no stat line, and the questions the
            // caller asks about it have no answers.
            null
        }

    /** Kills a process, and does not mind a JVM that refuses to. */
    private fun kill(handle: ProcessHandle) {
        try {
            handle.destroyForcibly()
        } catch (ignored: IllegalArgumentException) {
            // A process that is already gone.
        } catch (ignored: UnsupportedOperationException) {
            // A JVM that does not know how to kill a process.
        } catch (ignored: SecurityException) {
            // A JVM that is not allowed to.
        }
    }

    /** Removes a file, and does not mind a filesystem that refuses to. */
    private fun deleteQuietly(file: Path) {
        try {
            Files.deleteIfExists(file)
        } catch (ignored: IOException) {
            // A file that cannot be removed is a file in the temporary
            // directory, and it must not fail the call that made it.
        }
    }

    /** A file the wrapper writes the number of the session into. */
    private fun createMarker(): Path? =
        try {
            Files.createTempFile("supabase-cli-session", ".pid")
        } catch (ignored: IOException) {
            null
        }

    /**
     * The program that starts a session leader, when there is one and when it
     * EXECUTES what it is given.
     *
     * A `setsid` that FORKS leaves the JVM holding the handle of a program
     * that is already gone while the CLI runs on as somebody else's child —
     * and the JVM would then wait for the wrong program and kill the wrong
     * one. The launcher is therefore watched once: it is given a program that
     * writes its own number, and the launcher is only accepted when that
     * number is the number of the launcher itself.
     */
    private fun findLauncher(): Path? {
        LAUNCHERS.forEach { candidate ->
            if (!Files.isExecutable(candidate)) return@forEach
            if (executesInPlace(candidate)) return candidate
        }
        return null
    }

    /** Whether the launcher runs the program it is given, in its own place. */
    private fun executesInPlace(launcher: Path): Boolean {
        val pidFile = createProbeFile() ?: return false
        val result = probeResult(launcher, pidFile)
        deleteQuietly(pidFile)
        return result
    }

    /** The number the probe wrote, and whether it was the number of the probe. */
    private fun probeResult(
        launcher: Path,
        pidFile: Path,
    ): Boolean {
        val probe = startProbe(launcher, pidFile) ?: return false
        val finished = waitForProbe(probe)
        if (!finished) {
            probe.destroyForcibly()
        }
        val written = runCatching { Files.readString(pidFile).trim().toLongOrNull() }.getOrNull()
        return finished && written != null && written == probe.pid()
    }

    /** The probe: a program that writes the number of the process it runs in. */
    private fun startProbe(
        launcher: Path,
        pidFile: Path,
    ): Process? =
        try {
            ProcessBuilder(
                launcher.toString(),
                "sh",
                "-c",
                PROBE,
                "sh",
                pidFile.toString(),
            ).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        } catch (ignored: IOException) {
            null
        }

    /** Whether the probe answered in time. */
    private fun waitForProbe(probe: Process): Boolean =
        try {
            probe.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (stopped: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

    /** A file the probe writes the number of the process into. */
    private fun createProbeFile(): Path? =
        try {
            Files.createTempFile("setsid-probe", ".pid")
        } catch (ignored: IOException) {
            null
        }

    /** What `/proc` says about the group and the session of a process. */
    private class ProcStat(val pgid: Long, val session: Long)

    private val PROC_ROOT: Path = Paths.get("/proc")

    /** Where a session leader is started from, when the platform has one. */
    private val LAUNCHERS =
        listOf(
            Paths.get("/usr/bin/setsid"),
            Paths.get("/usr/sbin/setsid"),
            Paths.get("/bin/setsid"),
        )

    /**
     * The wrapper that writes the number of the session leader and becomes
     * the CLI.
     *
     * The shell writes its own number — the number of the session leader —
     * and then hands its place to the program it was given.
     */
    private const val WRAPPER = "echo \$\$ > \"\$1\"; shift; exec \"\$@\""

    /** The probe that writes the number of the process it runs in. */
    private const val PROBE = "echo \$\$ > \"\$1\""

    /** How long the launcher is given to answer the probe. */
    private const val PROBE_TIMEOUT_SECONDS = 10L

    /** How long the wrapper is given to write the number of the session. */
    private const val SESSION_WAIT_SECONDS = 5L
}

/**
 * A session the CLI leads.
 *
 * The session is the ownership: every process the CLI starts carries it,
 * and the kill of the session reaches all of them — the ones that were seen
 * and the ones that were not.
 */
internal class ProcessGroup(
    /** The group the CLI leads. */
    val pgid: Long,
    /** The session the CLI leads. */
    val session: Long,
)

/**
 * A program the call started, and the session it owns.
 *
 * The session is null where the platform cannot give the program one, and the
 * supervision is then the older one: the descendants the JVM can be asked
 * about, while the CLI is alive.
 */
internal class CliProcess(val process: Process, val group: ProcessGroup?)
