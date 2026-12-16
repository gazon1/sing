package com.singularity.todo.feature.reminders

import com.singularity.todo.core.error.runCatchingCancellable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Desktop lock: one file, held across processes, released when the holder dies.
 *
 * The Desktop app and the `fire-reminder` unit systemd runs are two JVMs that share a
 * database. The lock that keeps them from interleaving has to be something both of them
 * can see, and a file is.
 *
 * The lock is a real operating-system lock, so the tests here use real threads and real
 * waits rather than a virtual clock: a lock that is "held" only in a test scheduler
 * proves nothing about a lock the kernel holds, and the point of the class is that the
 * lock is held for the whole of the block.
 */
@Tag("fast")
class JvmCrossProcessReminderLockTest {
    private companion object {
        /** A budget for every wait; a wait that runs out is a failure, never a hang. */
        const val TIMEOUT_SECONDS = 10L

        /** How long the second owner is given to prove it is waiting for the lock. */
        const val BLOCKED_MS = 500L

        /** How often the holder's output file is looked at while waiting for its line. */
        const val POLL_MS = 50L

        /**
         * How long the holder process is given to start and take the lock.
         *
         * The holder is a second JVM, launched from its source file, and the source
         * launcher compiles that file before it runs: on a loaded machine that is seconds,
         * not milliseconds. The budget is generous on purpose — the test is about the
         * kernel's lock, not about how fast a JVM starts.
         */
        const val HOLDER_STARTUP_SECONDS = 120L
    }

    @TempDir
    lateinit var tempDir: File

    private fun lockFile() = File(tempDir, "reminder.lock")

    /**
     * Whether the operating system's lock on the file is free.
     *
     * The answer is asked of the kernel rather than inferred from a wait: a lock that is
     * "held" only in a test scheduler proves nothing about a lock the kernel holds.
     * `tryLock` answers `null` when another **process** holds the lock and throws when
     * the same **JVM** holds it — the second case is the one this test runs into, because
     * the owner of the lock is a coroutine of this JVM. Both mean the same thing here:
     * the lock is not free.
     */
    private fun lockIsFree(file: File): Boolean =
        FileChannel
            .open(file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            .use { channel ->
                try {
                    val lock = channel.tryLock()
                    if (lock == null) {
                        false
                    } else {
                        lock.release()
                        true
                    }
                } catch (_: OverlappingFileLockException) {
                    false
                }
            }

    /**
     * Two owners of the same file are serialized, whichever order they arrive in.
     *
     * The second one waits — that is the whole contract of a lock, and it is the reason
     * the delivery cannot show a notification for a moment the row no longer names.
     */
    @Test
    fun `two owners of the same file are serialized`() {
        val file = lockFile()
        val first = JvmCrossProcessReminderLock(file)
        val second = JvmCrossProcessReminderLock(file)
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val firstDone = CountDownLatch(1)
        val secondDone = CountDownLatch(1)
        val order = mutableListOf<String>()
        val lockWasHeld = AtomicReference<Boolean>()
        val scope = CoroutineScope(SupervisorJob())

        scope.launch {
            first.withLock {
                synchronized(order) { order += "first in" }
                holding.countDown()
                lockWasHeld.set(!lockIsFree(file))
                release.await()
                synchronized(order) { order += "first out" }
            }
            firstDone.countDown()
        }
        assertTrue(holding.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the first owner takes the lock")

        scope.launch {
            second.withLock {
                synchronized(order) { order += "second in" }
                secondEntered.countDown()
            }
            secondDone.countDown()
        }
        assertFalse(
            secondEntered.await(BLOCKED_MS, TimeUnit.MILLISECONDS),
            "the second owner must wait for the first one",
        )

        release.countDown()
        assertTrue(
            secondEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
            "the second owner gets the lock once the first one is done",
        )
        assertTrue(firstDone.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the first owner is done")
        assertTrue(secondDone.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the second owner is done")

        assertEquals(listOf("first in", "first out", "second in"), order)
        assertEquals(true, lockWasHeld.get(), "the operating system's lock is held for the whole of the block")
        assertTrue(lockIsFree(file), "the operating system's lock is released when the block is done")
        scope.cancel()
    }

    /**
     * A block that resumes on another thread still releases the lock.
     *
     * The block suspends — the notification is published, the database is written — and a
     * suspended coroutine resumes on whatever thread the dispatcher hands it. A lock that
     * is owned by a *thread* cannot survive that: releasing it from the thread the
     * coroutine resumed on throws, and the thread that took it stays the owner forever,
     * which blocks every later reminder on the host.
     *
     * The dispatcher below runs every continuation on a thread of its own, so the hop is
     * certain rather than likely — no sleep, no retry, no timing.
     */
    @Test
    fun `a block that resumes on another thread still releases the lock`() {
        val file = lockFile()
        val lock = JvmCrossProcessReminderLock(file, ioContext = FreshThreadDispatcher())
        val scope = CoroutineScope(SupervisorJob())
        val failure = AtomicReference<Throwable?>()
        val tookOn = AtomicReference<Int>()
        val resumedOn = AtomicReference<Int>()
        val tookName = AtomicReference<String>()
        val resumedName = AtomicReference<String>()
        val done = CountDownLatch(1)

        scope.launch {
            try {
                lock.withLock {
                    tookOn.set(System.identityHashCode(Thread.currentThread()))
                    tookName.set(Thread.currentThread().name)
                    hopToAnotherThread()
                    resumedOn.set(System.identityHashCode(Thread.currentThread()))
                    resumedName.set(Thread.currentThread().name)
                }
            } catch (t: Throwable) {
                failure.set(t)
            } finally {
                done.countDown()
            }
        }

        assertTrue(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the first owner is done")
        val thrown = failure.get()
        assertNull(thrown, "the lock is released by the thread the coroutine resumed on: $thrown")
        assertNotEquals(
            tookOn.get(),
            resumedOn.get(),
            "the test must really change threads, or it proves nothing: " +
                "took=${tookName.get()} resumed=${resumedName.get()}",
        )
        assertTrue(lockIsFree(file), "the operating system's lock is released too")

        val second = CountDownLatch(1)
        scope.launch {
            lock.withLock { second.countDown() }
        }
        assertTrue(
            second.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
            "the next owner gets the lock: the first one did not leave it behind",
        )
        scope.cancel()
    }

    /** A block that fails leaves the lock free for the next owner. */
    @Test
    fun `the lock is released after a failure`() {
        val file = lockFile()
        val lock = JvmCrossProcessReminderLock(file)
        val scope = CoroutineScope(SupervisorJob())
        val failure = AtomicReference<Throwable?>()
        val done = CountDownLatch(1)

        scope.launch {
            failure.set(
                runCatchingCancellable {
                    lock.withLock { throw IllegalStateException("the block failed") }
                }.exceptionOrNull(),
            )
            done.countDown()
        }

        assertTrue(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the first owner is done")
        assertTrue(
            failure.get() is IllegalStateException,
            "the failure of the block is the failure of the lock: ${failure.get()}",
        )
        assertTrue(lockIsFree(file), "the operating system's lock is released")

        val second = CountDownLatch(1)
        scope.launch {
            lock.withLock { second.countDown() }
        }
        assertTrue(second.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the next owner gets the lock")
        scope.cancel()
    }

    /** A cancelled owner leaves the lock free for the next one. */
    @Test
    fun `the lock is released after a cancellation`() {
        val file = lockFile()
        val lock = JvmCrossProcessReminderLock(file)
        val scope = CoroutineScope(SupervisorJob())
        val started = CountDownLatch(1)
        val job =
            scope.launch {
                lock.withLock {
                    started.countDown()
                    awaitCancellation()
                }
            }

        assertTrue(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the owner takes the lock")
        val finished = CountDownLatch(1)
        job.invokeOnCompletion { finished.countDown() }
        job.cancel()
        assertTrue(finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the cancelled owner is done")

        assertTrue(lockIsFree(file), "the operating system's lock is released")
        val second = CountDownLatch(1)
        scope.launch {
            lock.withLock { second.countDown() }
        }
        assertTrue(second.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the next owner gets the lock")
        scope.cancel()
    }

    /**
     * An owner cancelled while it waits for the lock never runs the block.
     *
     * The waiting owner is cancelled before the lock is free. The delivery it wanted to
     * make must not happen: nobody is waiting for that notification any more.
     */
    @Test
    fun `an owner cancelled while it waits for the lock never runs the block`() {
        val file = lockFile()
        val lock = JvmCrossProcessReminderLock(file)
        val scope = CoroutineScope(SupervisorJob())
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val entered = AtomicReference(false)

        scope.launch {
            lock.withLock {
                holding.countDown()
                release.await()
            }
        }
        assertTrue(holding.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the first owner takes the lock")

        val waiter =
            scope.launch {
                lock.withLock { entered.set(true) }
            }
        val waiterFinished = CountDownLatch(1)
        waiter.invokeOnCompletion { waiterFinished.countDown() }
        waiter.cancel()
        assertTrue(
            waiterFinished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
            "the cancelled waiter is done before the lock is free",
        )

        release.countDown()
        assertFalse(entered.get(), "the cancelled waiter must not run the block")
        scope.cancel()
    }

    /**
     * A holder that dies does not leave the lock behind.
     *
     * The lock is a fact the kernel holds on behalf of the open file description, not a
     * fact recorded in the file: a process that is killed releases it exactly as a
     * process that returns normally does. A lock file with a stale owner in it would
     * block every reminder on the machine until someone removed it by hand.
     */
    @Test
    fun `a holder that dies releases the lock`() {
        val java = File(System.getProperty("java.home"), "bin/java")
        assumeTrue(java.isFile, "no java binary to run the holder with")
        val file = lockFile()
        val holder = startHolder(java, file)
        val scope = CoroutineScope(SupervisorJob())
        try {
            assertEquals(
                "locked",
                holder.firstLine(HOLDER_STARTUP_SECONDS),
                "the holder must take the lock first",
            )
            // The question "is the operating system's lock free?" is asked of another
            // process: this JVM asks it of itself and gets the answer of its own
            // pending lock attempt, which is a different question.
            assertEquals(
                "locked",
                probeLockState(java, file),
                "the other process holds the operating system's lock",
            )

            val lock = JvmCrossProcessReminderLock(file)
            val acquired = CountDownLatch(1)
            val done = CountDownLatch(1)
            scope.launch {
                lock.withLock { acquired.countDown() }
                done.countDown()
            }
            assertFalse(
                acquired.await(BLOCKED_MS, TimeUnit.MILLISECONDS),
                "the lock is held by the other process",
            )

            holder.kill()
            assertTrue(
                holder.process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "the holder is gone",
            )

            assertTrue(
                acquired.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "the operating system's lock is released once the holder is dead",
            )
            assertTrue(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the waiter is done")
            assertEquals(
                "free",
                probeLockState(java, file),
                "the operating system's lock is free once the holder is dead",
            )
        } finally {
            scope.cancel()
            holder.kill()
        }
    }

    /**
     * An owner cancelled while it waits for the kernel's lock gives the wait up.
     *
     * The wait for the kernel's lock is a blocking wait, and a blocking wait that
     * ignores the cancellation parks its thread until the holder is done — the delivery
     * it was going to make is a delivery nobody asked for any more, and the thread it
     * parks is a thread the host cannot use for anything else in the meantime.
     *
     * The holder here is another process: only the kernel's lock makes this wait real,
     * and a mutex of this JVM would be waiting for a coroutine, not for a process.
     */
    @Test
    fun `an owner cancelled while it waits for the kernel lock gives the wait up`() {
        val java = File(System.getProperty("java.home"), "bin/java")
        assumeTrue(java.isFile, "no java binary to run the holder with")
        val file = lockFile()
        val holder = startHolder(java, file)
        val scope = CoroutineScope(SupervisorJob())
        try {
            assertEquals(
                "locked",
                holder.firstLine(HOLDER_STARTUP_SECONDS),
                "the holder must take the lock first",
            )

            val lock = JvmCrossProcessReminderLock(file)
            val entered = AtomicReference(false)
            val waiter = scope.launch { lock.withLock { entered.set(true) } }
            assertTrue(
                awaitKernelWait(),
                "the waiter is blocked in the kernel's lock",
            )

            val done = CountDownLatch(1)
            waiter.invokeOnCompletion { done.countDown() }
            waiter.cancel()
            assertTrue(
                done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "the cancelled waiter gives the wait up instead of parking until the holder is done",
            )
            assertFalse(entered.get(), "the cancelled waiter must not run the block")

            holder.kill()
            assertEquals(
                "free",
                probeLockState(java, file),
                "the cancelled waiter left no lock behind",
            )
        } finally {
            scope.cancel()
            holder.kill()
        }
    }

    /**
     * A dispatcher that runs every continuation on a thread of its own.
     *
     * It is how the test makes the thread hop certain: the lock is taken on one thread and
     * released on another, without a sleep and without a race to lose.
     */
    private class FreshThreadDispatcher : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            Thread(block, "reminder-lock-test").apply { isDaemon = true }.start()
        }
    }

    /**
     * Suspends and lets the dispatcher hand the continuation to a thread of its own.
     *
     * The dispatcher of the lock is [FreshThreadDispatcher]: every continuation it takes
     * runs on a thread of its own, so the hop after the yield is certain rather than
     * likely — no sleep, no retry, no race to lose.
     */
    private suspend fun hopToAnotherThread() {
        yield()
    }

    /**
     * Waits until a waiter of this JVM is blocked in the kernel's lock.
     *
     * The acquisition runs on a thread of its own, and that thread is the evidence: a
     * waiter that is parked in the kernel's lock has a stack that says so, and a thread
     * that never gets that far is a waiter that never reached the kernel. The answer is
     * looked for, not waited out with a fixed delay.
     *
     * The state of the thread is not the evidence: a wait in a native call shows up as
     * [Thread.State.RUNNABLE], because the thread is not waiting for a monitor — it is
     * inside the kernel.
     */
    private fun awaitKernelWait(): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            val blocked =
                Thread.getAllStackTraces().entries.any { (thread, stack) ->
                    thread.name == "reminder-lock-acquire" &&
                        stack.any { frame ->
                            frame.className.contains("FileChannel") && frame.methodName == "lock"
                        }
                }
            if (blocked) return true
            Thread.sleep(POLL_MS)
        }
        return false
    }

    /**
     * A separate process that takes the lock and then waits to be killed.
     *
     * A tiny Java program, run from its source file: the test needs a *different* process
     * to hold the lock, and the test classpath is not something a child process can be
     * pointed at reliably.
     *
     * The child writes to a file rather than to a pipe: a child that inherits the test's
     * stdout keeps that pipe open for as long as it lives, and the build then waits for
     * an end-of-file that only a dead child would send.
     */
    private class Holder(val process: Process, private val output: File) {
        /**
         * The first line the child printed, or null if it printed nothing in time.
         */
        fun firstLine(timeoutSeconds: Long): String? {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            while (System.nanoTime() < deadline) {
                if (output.isFile) {
                    output.readLines().firstOrNull { it.isNotBlank() }?.let { return it }
                }
                Thread.sleep(POLL_MS)
            }
            return null
        }

        fun kill() {
            process.destroyForcibly()
            process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }
    }

    private fun startHolder(
        java: File,
        lockFile: File,
    ): Holder {
        val source = File(tempDir, "LockHolder.java")
        source.writeText(
            """
            import java.io.File;
            import java.io.RandomAccessFile;
            import java.nio.channels.FileChannel;
            import java.nio.channels.FileLock;

            public class LockHolder {
                public static void main(String[] args) throws Exception {
                    RandomAccessFile raf = new RandomAccessFile(new File(args[0]), "rw");
                    FileChannel channel = raf.getChannel();
                    FileLock lock = channel.lock();
                    System.out.println("locked");
                    System.out.flush();
                    while (true) {
                        Thread.sleep(1000);
                    }
                }
            }
            """.trimIndent(),
        )
        val output = File(tempDir, "holder.out")
        val process =
            ProcessBuilder(java.path, source.path, lockFile.path)
                .redirectErrorStream(true)
                .redirectOutput(output)
                .start()
        return Holder(process, output)
    }

    /**
     * What another process sees of the operating system's lock on the file.
     *
     * "free" or "locked", answered by a second JVM that tries the lock and reports
     * what the kernel said. The question has to be asked of another process: a JVM
     * that holds a lock — or is waiting for one — gets
     * [java.nio.channels.OverlappingFileLockException] instead of the kernel's answer,
     * and that exception says something about this JVM, not about the file.
     *
     * The probe runs from its source file, like the holder: the test classpath is not
     * something a child process can be pointed at reliably.
     */
    private fun probeLockState(
        java: File,
        lockFile: File,
    ): String? {
        val source = File(tempDir, "ProbeLock.java")
        source.writeText(
            """
            import java.io.File;
            import java.io.RandomAccessFile;
            import java.nio.channels.FileChannel;
            import java.nio.channels.FileLock;
            import java.nio.channels.OverlappingFileLockException;

            public class ProbeLock {
                public static void main(String[] args) throws Exception {
                    RandomAccessFile raf = new RandomAccessFile(new File(args[0]), "rw");
                    FileChannel channel = raf.getChannel();
                    FileLock lock;
                    try {
                        lock = channel.tryLock();
                    } catch (OverlappingFileLockException e) {
                        System.out.println("locked");
                        System.out.flush();
                        return;
                    }
                    if (lock == null) {
                        System.out.println("locked");
                    } else {
                        lock.release();
                        System.out.println("free");
                    }
                    System.out.flush();
                }
            }
            """.trimIndent(),
        )
        val output = File(tempDir, "probe.out")
        val process =
            ProcessBuilder(java.path, source.path, lockFile.path)
                .redirectErrorStream(true)
                .redirectOutput(output)
                .start()
        val finished = process.waitFor(HOLDER_STARTUP_SECONDS, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            return null
        }
        return output.readLines().firstOrNull { it.isNotBlank() }
    }
}
