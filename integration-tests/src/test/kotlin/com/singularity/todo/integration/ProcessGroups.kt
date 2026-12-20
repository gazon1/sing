package com.singularity.todo.integration

import com.singularity.todo.core.process.StandardProcessRunner
import org.zeroturnaround.exec.ProcessExecutor
import org.zeroturnaround.exec.ProcessResult
import org.zeroturnaround.exec.listener.ProcessListener
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Linux session creation, identity and signalling. The CLI itself is executed by zt-exec. */
internal object ProcessGroups {
    private val procRoot = Path.of("/proc")
    private val launcher: Path? by lazy { findLauncher() }
    private val signalRunner = StandardProcessRunner(outputLimit = 1024)
    private val killBinary = Path.of("/bin/kill")
    val supported: Boolean
        get() = launcher != null && ownSessionId() != null && Files.isExecutable(killBinary)

    fun start(
        command: List<String>,
        processExecutor: ProcessExecutor = ProcessExecutor(),
    ): CliProcess {
        if (Thread.interrupted()) throw InterruptedException()
        val sessionLauncher = launcher.takeIf { supported }
        if (Thread.interrupted()) throw InterruptedException()
        val marker = sessionLauncher?.let { createMarker() }
        return start(command, sessionLauncher, marker, processExecutor)
    }

    // The explicit launcher and marker allow faults in the real launch protocol to be tested.
    internal fun start(
        command: List<String>,
        sessionLauncher: Path?,
        marker: Path?,
        processExecutor: ProcessExecutor = ProcessExecutor(),
        releaseSession: (ProcessHandle, Long) -> Boolean = ::releasePossibleSession,
    ): CliProcess {
        val sessionCommand =
            if (sessionLauncher != null && marker != null) {
                listOf(sessionLauncher.toString(), "sh", "-c", WRAPPER, "sh", marker.toString()) + command
            } else {
                null
            }
        var process: Process? = null
        var future: Future<ProcessResult>? = null
        try {
            val started =
                processExecutor
                    .command(sessionCommand ?: command)
                    .stopper(null)
                    .addListener(
                        object : ProcessListener() {
                            override fun afterStart(
                                child: Process,
                                executor: ProcessExecutor,
                            ) {
                                process = child
                            }
                        },
                    ).start()
            future = started.future
            val group = if (sessionCommand != null) ownedSession(checkNotNull(marker), started.process) else null
            marker?.let { Files.deleteIfExists(it) }
            return CliProcess(started.process, group, future)
        } catch (failure: Throwable) {
            process?.let { child ->
                runCatching {
                    cleanupFailedStart(child, releaseSession.takeIf { sessionCommand != null }, failure)
                }.onFailure(failure::addSuppressed)
            }
            future?.cancel(true)
            runCatching { marker?.let { Files.deleteIfExists(it) } }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    private fun ownedSession(
        marker: Path,
        process: Process,
    ): ProcessGroup {
        val pid = process.pid()
        val reported = readMarker(marker)
        val own = statOf(ProcessHandle.current().pid())
        check(
            reported != null && reported.pid == pid && reported.session == pid && reported.pgid == pid &&
                own != null && reported.session != own.session && reported.pgid != own.pgid,
        ) {
            "the Supabase CLI session could not be confirmed: marker $marker named ${reported?.pid}, expected PID $pid"
        }
        // A short-lived leader may already have exited. Its own /proc record in the
        // marker survives that exit. A still-present leader must agree with it.
        val actual = statOf(pid)
        check(actual == null || (actual.session == reported.session && actual.pgid == reported.pgid)) {
            "the Supabase CLI session could not be confirmed: PID $pid belongs to session ${actual?.session}"
        }
        if (Thread.interrupted()) throw InterruptedException()
        return ProcessGroup(reported.pgid, reported.session, process.toHandle())
    }

    private fun readMarker(marker: Path): ProcStat? {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (Thread.interrupted()) throw InterruptedException()
            parseStat(marker.toFile().readText())?.let { return it }
            Thread.sleep(1)
        }
        if (Thread.interrupted()) throw InterruptedException()
        return null
    }

    private fun cleanupFailedStart(
        process: Process,
        releaseSession: ((ProcessHandle, Long) -> Boolean)?,
        failure: Throwable,
    ) {
        val known =
            runCatching { process.descendants().toList() }.getOrElse {
                failure.addSuppressed(it)
                emptyList()
            }
        // Stop the actual launcher before looking for a possible newly created
        // session. Never use an untrusted marker as the target of a signal.
        runCatching { stopHandles(known + process.toHandle(), force = true) }.onFailure(failure::addSuppressed)
        if (releaseSession != null) {
            runCatching {
                // The launcher was verified to exec in place. Its PID is only a
                // candidate SESSION to inspect; PGIDs come from kernel records.
                check(releaseSession(process.toHandle(), KILL_GRACE_MILLIS)) {
                    "the possible Supabase CLI session ${process.pid()} was not released"
                }
            }.onFailure(failure::addSuppressed)
        }
    }

    /**
     * Releases all process groups still belonging to the owned session. Each signal
     * targets a PGID read from /proc, including additional groups created in that session.
     */
    fun killSession(
        group: ProcessGroup,
        graceMillis: Long,
    ): Boolean =
        synchronized(group) {
            if (!group.released) {
                group.released = releaseSession(group.session, group.leader, graceMillis)
            }
            group.released
        }

    internal fun releasePossibleSession(
        leader: ProcessHandle,
        graceMillis: Long,
    ): Boolean = releaseSession(leader.pid(), leader, graceMillis)

    private fun releaseSession(
        session: Long,
        leader: ProcessHandle,
        graceMillis: Long,
    ): Boolean {
        val own = checkNotNull(statOf(ProcessHandle.current().pid())) { "cannot identify the session of the JVM" }
        require(session != own.session) { "refusing to kill the session of the test JVM" }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(graceMillis)
        val termDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(minOf(TERM_GRACE_MILLIS, graceMillis / 2))
        val termSent = mutableSetOf<Long>()
        var signalFailure: Throwable? = null
        var interrupted = Thread.interrupted()
        try {
            while (System.nanoTime() < deadline) {
                // A recycled leader PID means the former session is gone: Linux
                // reserves its number until the last session member exits.
                val groups = activeGroups(session, leader)
                if (groups.isEmpty()) return true
                val signal = if (System.nanoTime() < termDeadline) "TERM" else "KILL"
                val pending = if (signal == "TERM") groups - termSent else groups
                for (pgid in pending) {
                    try {
                        signalGroup(session, pgid, leader, signal, deadline)
                        termSent.add(pgid)
                    } catch (stopped: InterruptedException) {
                        interrupted = true
                    } catch (failure: Exception) {
                        signalFailure = failure
                    }
                }
                try {
                    Thread.sleep(50)
                } catch (stopped: InterruptedException) {
                    interrupted = true
                }
            }
            val released = activeGroups(session, leader).isEmpty()
            if (!released) signalFailure?.let { throw it }
            return released
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun activeGroups(
        session: Long,
        leader: ProcessHandle,
    ): List<Long> = if (leaderReplaced(leader)) emptyList() else membersOfSession(session).map { it.pgid }.distinct()

    private fun signalGroup(
        session: Long,
        pgid: Long,
        leader: ProcessHandle,
        signal: String,
        deadline: Long,
    ) {
        val remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
        if (remainingMillis <= 0) return
        val own = checkNotNull(statOf(ProcessHandle.current().pid()))
        require(pgid > 1 && pgid != own.pgid && session != own.session) { "refusing to signal process group $pgid" }
        // Recheck membership: an empty or reused group must not be signalled.
        if (leaderReplaced(leader) || membersOfSession(session).none { it.pgid == pgid }) return
        val result =
            signalRunner.run(
                listOf(killBinary.toString(), "-s", signal, "--", "-$pgid"),
                Duration.ofMillis(minOf(2_000L, remainingMillis)),
            )
        check(result.exitCode == 0 || membersOfSession(session).none { it.pgid == pgid }) {
            "$signal to group $pgid failed: ${result.stderr}"
        }
    }

    private fun leaderReplaced(leader: ProcessHandle): Boolean =
        ProcessHandle.of(leader.pid()).map { it != leader }.orElse(false)

    /** End descendants observed outside the owned session, or the weaker fallback tree. */
    fun stopHandles(
        handles: Collection<ProcessHandle>,
        force: Boolean = false,
    ) {
        val known = handles.distinct()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(KILL_GRACE_MILLIS)
        val termDeadline = if (force) 0L else System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TERM_GRACE_MILLIS)
        val termSent = mutableSetOf<ProcessHandle>()
        var signalFailure: Throwable? = null
        var interrupted = Thread.interrupted()
        try {
            while (known.any { it.isAlive } && System.nanoTime() < deadline) {
                val forceNow = System.nanoTime() >= termDeadline
                known.filter { it.isAlive }.forEach { handle ->
                    if (forceNow || termSent.add(handle)) {
                        runCatching {
                            if (forceNow) handle.destroyForcibly() else handle.destroy()
                        }.onFailure { signalFailure = it }
                    }
                }
                try {
                    Thread.sleep(50)
                } catch (stopped: InterruptedException) {
                    interrupted = true
                }
            }
            if (known.any { it.isAlive }) {
                throw IllegalStateException("processes from the CLI invocation are still running", signalFailure)
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun membersOfSession(session: Long): List<ProcStat> =
        checkNotNull(procRoot.toFile().listFiles()) { "cannot inspect Linux processes" }.mapNotNull { entry ->
            entry.name.toLongOrNull()?.let(::statOf)?.takeIf { stat ->
                stat.session == session && ProcessHandle.of(stat.pid).map { it.isAlive }.orElse(false)
            }
        }

    fun sessionOf(pid: Long): Long? = statOf(pid)?.session

    /**
     * The pipes the CLI writes its output to. The number is the inode of the
     * pipe END, and the end the CLI holds is the writing one: the reading end
     * lives in this JVM, and it is the reading end that waits for the writing
     * one to be closed everywhere.
     */
    internal fun pipeInodes(pid: Long): Set<Long> =
        listOf(1, 2)
            .mapNotNull { descriptor ->
                pipeInode(procRoot.resolve(pid.toString()).resolve("fd").resolve(descriptor.toString()))
            }.toSet()

    /**
     * The processes that still hold the writing end of one of the pipes. A
     * process that inherited the descriptor of the CLI holds its output open
     * after the CLI is gone, and it is the reason a command that has already
     * finished does not come back.
     *
     * The session of this JVM is never returned: a process of our own session
     * is released by the tree the watcher observed, not by a signal sent from
     * the outside.
     */
    internal fun pipeHolders(inodes: Set<Long>): List<Long> {
        if (inodes.isEmpty()) return emptyList()
        val own = ProcessHandle.current().pid()
        val ownSession = ownSessionId()
        return procRoot
            .toFile()
            .listFiles()
            .orEmpty()
            .mapNotNull { entry -> entry.name.toLongOrNull() }
            .filter { pid -> pid != own && pid > 1 }
            .filter { pid -> ownSession == null || sessionOf(pid) != ownSession }
            .filter { pid -> holdsPipe(pid, inodes) }
    }

    private fun holdsPipe(
        pid: Long,
        inodes: Set<Long>,
    ): Boolean {
        val descriptors =
            procRoot
                .resolve(pid.toString())
                .resolve("fd")
                .toFile()
                .listFiles() ?: return false
        return descriptors.any { descriptor -> pipeInode(descriptor.toPath())?.let { it in inodes } == true }
    }

    private fun pipeInode(descriptor: Path): Long? =
        try {
            val target = Files.readSymbolicLink(descriptor).toString()
            if (target.startsWith("pipe:[") && target.endsWith("]")) {
                target.removePrefix("pipe:[").removeSuffix("]").toLongOrNull()
            } else {
                null
            }
        } catch (ignored: IOException) {
            null
        }

    fun ownSessionId(): Long? = sessionOf(ProcessHandle.current().pid())

    private fun statOf(pid: Long): ProcStat? =
        try {
            parseStat(
                procRoot
                    .resolve(pid.toString())
                    .resolve("stat")
                    .toFile()
                    .readText(),
            )
        } catch (ignored: IOException) {
            null
        }

    /** Linux stat: PID (comm) state ppid pgrp session ...; comm may contain parentheses. */
    private fun parseStat(text: String): ProcStat? {
        val pid = text.substringBefore(' ').toLongOrNull()
        val fields =
            text
                .substringAfterLast(')')
                .trim()
                .split(' ')
                .filter { it.isNotEmpty() }
        val pgid = fields.getOrNull(2)?.toLongOrNull()
        val session = fields.getOrNull(3)?.toLongOrNull()
        return if (pid != null && pgid != null && session != null) ProcStat(pid, pgid, session) else null
    }

    private fun createMarker(): Path? =
        try {
            Files.createTempFile("supabase-cli-session", ".pid")
        } catch (ignored: IOException) {
            null
        }

    private fun findLauncher(): Path? =
        listOf(Path.of("/usr/bin/setsid"), Path.of("/usr/sbin/setsid"), Path.of("/bin/setsid"))
            .firstOrNull { Files.isExecutable(it) && executesInPlace(it) }

    private fun executesInPlace(candidate: Path): Boolean {
        val marker = createMarker() ?: return false
        return try {
            val started =
                ProcessExecutor(
                    listOf(candidate.toString(), "sh", "-c", PROBE, "sh", marker.toString()),
                ).start()
            try {
                val result = started.future.get(10, TimeUnit.SECONDS)
                val stat = parseStat(marker.toFile().readText())
                result.exitValue == 0 && stat != null && stat.pid == started.process.pid() &&
                    stat.pid == stat.session && stat.pid == stat.pgid
            } catch (failure: Throwable) {
                runCatching { stopHandles(listOf(started.process.toHandle()), force = true) }
                    .onFailure(failure::addSuppressed)
                started.future.cancel(true)
                throw failure
            }
        } catch (failure: Exception) {
            if (failure is InterruptedException || failure.suppressed.isNotEmpty()) throw failure
            false
        } finally {
            try {
                Files.deleteIfExists(marker)
            } catch (ignored: IOException) {
                // The probe has ended even if its temporary marker cannot be removed.
            }
        }
    }

    private data class ProcStat(val pid: Long, val pgid: Long, val session: Long)

    // The shell writes its actual kernel identity before exec replaces it with the CLI.
    private const val PROBE = "IFS= read -r stat < /proc/\$\$/stat && printf '%s\\n' \"\$stat\" > \"\$1\""
    private const val WRAPPER = "$PROBE && shift && exec \"\$@\""
    private const val TERM_GRACE_MILLIS = 1_000L
    const val KILL_GRACE_MILLIS = 30_000L
}

internal class ProcessGroup(val pgid: Long, val session: Long, val leader: ProcessHandle) {
    var released = false
}

internal class CliProcess(val process: Process, val group: ProcessGroup?, val future: Future<ProcessResult>)
