package com.singularity.todo.feature.reminders

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * The Desktop lock: one file, one key, held across processes.
 *
 * ## Why a lock file
 *
 * The two processes that share the reminders are the desktop app and the `fire-reminder`
 * unit systemd runs for a one-shot. They share a database and a systemd manager, and they
 * do not share a mutex — a mutex is an object in one process. What they can share is a
 * file, and the operating system can arbitrate a file.
 *
 * The alternative was a database-level claim: the delivery would atomically mark the row
 * as claimed for the fire moment it was armed for, and a move would only be allowed to
 * write a fire moment nobody had claimed. That is a schema change, a migration, and a
 * recovery story for a delivery that claimed a row and died before publishing — a much
 * larger surface than the defect needs. The lock file needs no schema, no migration and
 * no recovery: if the process dies, the operating system drops the lock with it.
 *
 * ## One key, and it is stable
 *
 * The lock file is named by the app's data directory, which both processes resolve the
 * same way. It does not depend on the profile, on the reminder, on the moment or on
 * anything else that differs between the two processes — so the two processes lock the
 * same file, which is the only way a lock file is a lock and not two unrelated files that
 * happen to have the same name.
 *
 * One file for the whole reminder subsystem, rather than one per reminder: every owner of
 * a reminder goes through [ReminderMutationCoordinator], and a key that every owner has to
 * compute is a key that some owner can compute differently. A missed key is a missed
 * lock, and a missed lock is the defect this class exists to remove.
 *
 * ## What happens when a holder dies
 *
 * Nothing special: the lock is an advisory lock the kernel holds on behalf of the open
 * file description, and closing the description releases it. A process that is killed —
 * `SIGKILL`, a crash, a power loss — releases the lock exactly as a process that returns
 * normally does. There is no lock file to clean up and no stale lock to break, because
 * the lock is not a fact recorded in the file: the file only names the lock.
 *
 * ## The same JVM
 *
 * The kernel's lock belongs to the open file description, and a second attempt to lock
 * the same file from the same JVM fails with an overlapping-lock error rather than
 * waiting. The in-process mutex of [ReminderMutationCoordinator] already serializes the
 * coroutines of one JVM, but two coordinators in one JVM — a test, or a second graph —
 * would hit that error. The registry below serializes them first, so the second one waits
 * for the first, exactly as a second process would.
 *
 * That registry holds a **coroutine** mutex, and it has to: the block it guards suspends,
 * and a suspended coroutine resumes on whatever thread the dispatcher hands it. A
 * `ReentrantLock` is owned by the thread that took it, so releasing it from the thread
 * the coroutine resumed on throws `IllegalMonitorStateException` — and the original
 * thread stays the owner forever, which blocks every later reminder on the host. A
 * coroutine mutex has no thread affinity: it is released by the coroutine that took it,
 * wherever that coroutine happens to run.
 */
class JvmCrossProcessReminderLock(
    private val lockFile: File,
    /**
     * The dispatcher the file lock is taken on.
     *
     * Injected rather than hardcoded, so a caller — or a test — can drive the lock from a
     * dispatcher it controls. The default is the platform's IO dispatcher: a file lock is
     * a blocking wait, and blocking the thread that asked for a reminder would be the
     * wrong thing to do to it.
     */
    private val ioContext: CoroutineContext = Dispatchers.IO,
) : CrossProcessReminderLock {
    override suspend fun <T> withLock(block: suspend () -> T): T =
        withContext(ioContext) {
            lockFile.parentFile?.mkdirs()
            val jvmMutex = jvmMutexes.computeIfAbsent(lockFile.absolutePath) { Mutex() }
            jvmMutex.withLock {
                FileChannel
                    .open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                    .use { channel ->
                        channel.lock().use {
                            // A coroutine that was cancelled while it waited for the lock
                            // must not deliver a notification nobody is waiting for any
                            // more. The kernel lock cannot be interrupted by a coroutine
                            // cancellation, so the cancellation is checked here, once the
                            // lock is ours and before the block runs.
                            coroutineContext.ensureActive()
                            block()
                        }
                    }
            }
        }

    private companion object {
        /** One lock per file path per JVM; see the class KDoc. */
        val jvmMutexes = ConcurrentHashMap<String, Mutex>()
    }
}
