package com.singularity.todo.importer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The file lock of a publication, waited for across processes.
 *
 * The lock is a lock of the operating system, and the operating system holds
 * it for a process: a lock that this JVM holds cannot be taken by it again,
 * so the contention comes from another process. The tests hold the lock in a
 * second JVM and watch what a publication does while it waits for it.
 *
 * The lock is one lock for every publication of this CLI, so the file that
 * holds it is one file as well: two publications of two different
 * destinations take their turn too.
 */
class PublicationLockTest {
    @Test
    fun `two publications of different destinations take their turn`() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val second = CompletableDeferred<Unit>()

            val first =
                async(Dispatchers.Default) {
                    PublicationLock.withPublicationLock {
                        entered.complete(Unit)
                        release.await()
                    }
                }
            entered.await()

            val waiter =
                async(Dispatchers.Default) {
                    PublicationLock.withPublicationLock { second.complete(Unit) }
                }
            withContext(Dispatchers.Default) { delay(300) }

            assertFalse(
                second.isCompleted,
                "the second publication waits for the lock the first one holds",
            )

            release.complete(Unit)
            first.await()
            withRealTimeout { second.await() }
            waiter.await()
        }

    @Test
    fun `a publication waits for the file lock of another process and goes on`() =
        runTest {
            val holder = LockHolder(PublicationLock.lockPath())
            try {
                holder.awaitLock()
                val entered = CompletableDeferred<Unit>()
                val publication =
                    async(Dispatchers.Default) {
                        PublicationLock.withPublicationLock { entered.complete(Unit) }
                    }
                withContext(Dispatchers.Default) { delay(500) }

                assertFalse(
                    entered.isCompleted,
                    "the publication waits for the lock the other process holds",
                )

                holder.release()
                withRealTimeout { entered.await() }
                publication.await()
            } finally {
                holder.destroy()
            }
        }

    @Test
    fun `the lock is free when the process that holds it ends`() =
        runTest {
            val holder = LockHolder(PublicationLock.lockPath())
            try {
                holder.awaitLock()
                val entered = CompletableDeferred<Unit>()
                val publication =
                    async(Dispatchers.Default) {
                        PublicationLock.withPublicationLock { entered.complete(Unit) }
                    }
                withContext(Dispatchers.Default) { delay(500) }

                assertFalse(
                    entered.isCompleted,
                    "the publication waits for the lock the other process holds",
                )

                holder.destroy()

                withRealTimeout { entered.await() }
                publication.await()
            } finally {
                holder.destroy()
            }
        }

    @Test
    fun `a cancelled publication stops waiting for the file lock`() =
        runTest {
            val holder = LockHolder(PublicationLock.lockPath())
            try {
                holder.awaitLock()
                val entered = CompletableDeferred<Unit>()
                val publication =
                    async(Dispatchers.Default) {
                        PublicationLock.withPublicationLock { entered.complete(Unit) }
                    }
                withContext(Dispatchers.Default) { delay(500) }

                assertFalse(
                    entered.isCompleted,
                    "the publication waits for the lock the other process holds",
                )

                publication.cancel()
                withRealTimeout { publication.join() }

                assertTrue(publication.isCancelled, "the cancelled publication stops waiting")
                assertTrue(holder.isAlive, "the other process still holds its lock")
                assertFalse(entered.isCompleted, "the cancelled publication does not enter the lock")
            } finally {
                holder.destroy()
            }
        }
}

/**
 * A timeout in real time.
 *
 * The test scheduler counts virtual time, and the processes of these tests
 * are real: a timeout that the scheduler counts would fire before the other
 * process has even started.
 */
private suspend fun <T> withRealTimeout(block: suspend () -> T): T =
    withContext(Dispatchers.Default) {
        withTimeout(30.seconds) { block() }
    }

/**
 * A second process that holds the file lock of a publication.
 *
 * The lock is held until the standard input of the process is closed, which
 * is how the test says that the lock is free again.
 */
private class LockHolder(lockFile: Path) {
    private val process =
        ProcessBuilder(
            javaBin(),
            "-cp",
            classpath(),
            "com.singularity.todo.importer.PublicationLockHolderMainKt",
            lockFile.toString(),
        ).redirectErrorStream(true)
            .start()

    private val locked = CompletableDeferred<Unit>()

    init {
        val reader = process.inputStream.bufferedReader()
        Thread {
            val line = reader.readLine()
            if (line?.contains("locked") == true) {
                locked.complete(Unit)
            } else {
                locked.completeExceptionally(IllegalStateException("the holder did not take the lock: $line"))
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    /** Waits until the other process holds the lock. */
    suspend fun awaitLock() {
        withContext(Dispatchers.Default) {
            withTimeout(30.seconds) { locked.await() }
        }
    }

    /** Says that the lock is free again. */
    fun release() {
        process.outputStream.close()
    }

    /** Whether the other process is still there. */
    val isAlive: Boolean
        get() = process.isAlive

    /** Ends the other process, whatever it is doing. */
    fun destroy() {
        process.destroyForcibly()
        process.waitFor(10, TimeUnit.SECONDS)
    }

    private fun javaBin(): String = "${System.getProperty("java.home")}/bin/java"

    private fun classpath(): String =
        System.getProperty("synthetic.test.classpath", System.getProperty("java.class.path"))
}
