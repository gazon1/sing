package com.singularity.todo.feature.reminders

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
    }

    @TempDir
    lateinit var tempDir: File

    private fun lockFile() = File(tempDir, "reminder.lock")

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
        val scope = CoroutineScope(SupervisorJob())

        scope.launch {
            first.withLock {
                synchronized(order) { order += "first in" }
                holding.countDown()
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
            assertEquals("locked", holder.firstLine(TIMEOUT_SECONDS), "the holder must take the lock first")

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
                "the lock is free once the holder is dead",
            )
            assertTrue(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the waiter is done")
        } finally {
            scope.cancel()
            holder.kill()
        }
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
}
