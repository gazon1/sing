package com.singularity.todo.importer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * The lock that serializes the publications of this CLI.
 *
 * Two runs that publish must not interleave: the archive of one and the
 * sidecar of the other would describe different datasets. The lock is what
 * makes the check and the move one step. A publication writes more than one
 * path — the archive and its sidecar — and the lock covers all of them.
 *
 * ## One lock for every publication, and why
 *
 * The lock is taken for the whole publication, not for a path: the staging of
 * the bytes happens before it, and under it are the backup of the previous
 * files, the replacement of the destination, the rollback and the cleanup.
 *
 * A lock per destination would have to tell the destinations apart first, and
 * a path is written in more than one way: `..`, a relative name, a symlinked
 * parent directory, and on a case-insensitive filesystem a name that differs
 * only in case. Two spellings of one place that are not told apart are two
 * locks of one file, and two publications that hold them write to one file at
 * the same time — the archive of one run under the sidecar of another. One
 * lock has no such gap: it is the same lock for every publication, however
 * the paths are written, and a publication that must not share a file with
 * another one is refused before it starts (see
 * [PublicationPaths.physicalPathOf]).
 *
 * The price is that two publications of two different destinations take their
 * turn as well. A CLI publishes one dataset at a time, and the staging of the
 * bytes — the part that takes the time — happens before the lock, so the
 * publications of different destinations still overlap where it matters.
 *
 * ## Two layers, and why
 *
 * *The threads of one JVM* are serialized by a coroutine [Mutex]. A mutex is
 * owned by a coroutine, not by a thread, so it survives a suspension: a
 * publication that waits for the disk while it holds the lock comes back on
 * another thread and still holds it. A thread-owned lock does not survive that,
 * and the publication that released it on a thread that does not own it fails
 * with `IllegalMonitorStateException`.
 *
 * *The processes of one machine* are serialized by an OS file lock: a file in
 * the system temp directory. The wait for it is the wait of the operating
 * system — the lock is released when the other process is done — and it is
 * interruptible: a cancelled publication interrupts the wait, closes the
 * channel and stops waiting.
 *
 * The lock file lives in `java.io.tmpdir`, so two processes are serialized
 * against each other only when they use the same temp directory — that is the
 * contract the lock has, and the README says so rather than promising a lock
 * that spans machines.
 */
internal object PublicationLock {
    /** The one coroutine lock of this JVM: every publication of it takes this. */
    private val mutex = Mutex()

    /**
     * Runs the block with the publication lock held.
     *
     * The lock is taken in the order that matters: the coroutine lock first,
     * so that the threads of this JVM queue up, and the file lock second, so
     * that the processes of this machine do.
     */
    suspend fun <T> withPublicationLock(block: suspend () -> T): T {
        mutex.withLock {
            val channel = FileChannel.open(lockPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            try {
                val lock = awaitLock(channel)
                return try {
                    block()
                } finally {
                    lock.release()
                }
            } finally {
                channel.close()
            }
        }
    }

    /**
     * Waits for the file lock, and lets the cancellation of the waiting
     * coroutine interrupt the wait.
     *
     * The operating system releases the lock when the other process is done,
     * so there is nothing to poll for: the lock itself waits. The wait runs on
     * a thread of the IO pool, which is the pool for blocking work, and the
     * coroutine that waits can be cancelled: the thread that waits is
     * interrupted, the channel is closed and the wait ends.
     *
     * The pool is asked for one thread, and that is the exact size of the
     * wait: this JVM holds one publication lock, so one coroutine of it waits
     * for the file lock at a time. The limit is not a throttle of the
     * publications — they wait for the lock anyway — it is the size of the
     * queue of the one wait that is possible.
     */
    private suspend fun awaitLock(channel: FileChannel): FileLock {
        try {
            return runInterruptible(lockWaitDispatcher) { channel.lock() }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (interrupted: IOException) {
            // An interrupted wait fails with the failure of the interrupt and
            // not with the cancellation that caused it: the channel is closed
            // and the lock is not taken. The cancellation is what the caller
            // has to read, so it is the one that is thrown — the interrupted
            // wait is only reported when nothing was cancelled.
            currentCoroutineContext().ensureActive()
            throw interrupted
        }
    }

    /** The thread of the IO pool the wait for the file lock runs on. */
    private val lockWaitDispatcher = Dispatchers.IO.limitedParallelism(LOCK_WAIT_THREADS)

    /** The file that holds the lock of the publications of this machine. */
    internal fun lockPath(): Path {
        val dir = Path.of(System.getProperty("java.io.tmpdir"), LOCK_DIRECTORY)
        Files.createDirectories(dir)
        return dir.resolve(LOCK_FILE_NAME)
    }

    /** The directory the publication lock lives in. */
    private const val LOCK_DIRECTORY = "singularity-dataset-locks"

    /** The name of the file that holds the lock of the publications. */
    private const val LOCK_FILE_NAME = "publication.lock"

    /** How many threads of the IO pool wait for the file lock at the same time. */
    private const val LOCK_WAIT_THREADS = 1
}
