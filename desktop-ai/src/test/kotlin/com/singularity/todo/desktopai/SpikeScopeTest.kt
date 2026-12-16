package com.singularity.todo.desktopai

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The lifecycle of the scope the spike runs its tools in.
 *
 * The scope owns threads, so closing it has to answer a question the caller
 * cannot answer on its own: are the threads the scope owned really gone when
 * the close returns? A close that only asks for the shutdown answers nothing,
 * and these tests are what says the difference.
 */
@Tag("fast")
class SpikeScopeTest {
    @Test
    fun `closing the scope cancels the coroutine it owns`() {
        val spikeScope = SpikeScope()
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)

        spikeScope.scope.launch {
            started.countDown()
            try {
                awaitCancellation()
            } finally {
                cancelled.countDown()
            }
        }
        assertTrue(started.await(5, SECONDS), "the coroutine has to be running before the scope is closed")

        spikeScope.close()

        assertEquals(
            0L,
            cancelled.count,
            "closing the scope has to cancel the coroutine it owns",
        )
    }

    @Test
    fun `close waits for the task the scope owns to finish`() {
        val spikeScope = SpikeScope()
        val order = AtomicInteger()
        val task = BlockingTask(order)
        task.launchIn(spikeScope.scope)
        assertTrue(task.started.await(5, SECONDS), "the task has to be running before the scope is closed")

        val closeReturned = CountDownLatch(1)
        val closeFailure = AtomicReference<Exception?>(null)
        val closeOrder = AtomicInteger()
        val closer =
            thread {
                try {
                    spikeScope.close()
                } catch (failure: Exception) {
                    closeFailure.set(failure)
                } finally {
                    closeOrder.set(order.incrementAndGet())
                    closeReturned.countDown()
                }
            }

        try {
            assertTrue(task.interrupted.await(5, SECONDS), "the task has to be interrupted by the shutdown")
            // The task is still running: it only ends when the test releases it. A
            // close that returns now would return while the scope still owns a
            // running task, which is the defect this test exists for.
            assertFalse(closeReturned.await(300, MILLISECONDS), "close returned while the task was still running")
            assertEquals(1L, task.finished.count, "the task has to still be running")
        } finally {
            task.release.countDown()
        }

        assertTrue(closeReturned.await(10, SECONDS), "close has to return")
        assertTrue(task.finished.await(5, SECONDS), "the task has to finish")
        closer.join(5_000)
        assertEquals(null, closeFailure.get(), "close has to succeed")
        assertTrue(spikeScope.terminated, "a closed scope has no thread left")
        assertTrue(
            task.finishedOrder.get() < closeOrder.get(),
            "the task the scope owns has to finish before close returns",
        )
    }

    @Test
    fun `closing the scope twice is safe`() {
        val spikeScope = SpikeScope()

        spikeScope.close()
        spikeScope.close()

        // The second close finds the shutdown already done and reports the same
        // outcome, so the scope stays closed and says so.
        assertFalse(spikeScope.scope.isActive, "a closed scope accepts no more work")
    }

    @Test
    fun `an interrupt of the calling thread is not lost`() {
        val spikeScope = SpikeScope()
        val task = StubbornTask()
        task.launchIn(spikeScope.scope)
        assertTrue(task.started.await(5, SECONDS), "the task has to be running before the scope is closed")

        Thread.currentThread().interrupt()
        try {
            val failure = assertFailsWith<SpikeScopeShutdownException> { spikeScope.close() }

            assertTrue(
                failure.cause is InterruptedException,
                "the failure has to say that the wait was interrupted",
            )
            assertTrue(
                Thread.currentThread().isInterrupted,
                "the interrupt of the calling thread must survive the failed close",
            )
        } finally {
            // The flag belongs to the test thread, and a test JVM that carries it
            // into the next test is a test JVM that fails for the wrong reason.
            Thread.interrupted()
            task.release.countDown()
        }
    }

    @Test
    fun `close gives up when a task ignores the interrupt`() {
        val spikeScope = SpikeScope()
        val task = StubbornTask()
        task.launchIn(spikeScope.scope)
        assertTrue(task.started.await(5, SECONDS), "the task has to be running before the scope is closed")

        val startedAt = System.nanoTime()
        try {
            val failure = assertFailsWith<SpikeScopeShutdownException> { spikeScope.close() }
            val waitedMillis = (System.nanoTime() - startedAt) / 1_000_000

            assertTrue(
                failure.message.orEmpty().contains("did not stop"),
                "the failure has to say that the threads did not stop",
            )
            assertTrue(waitedMillis >= 4_000, "close has to wait for its bound, waited $waitedMillis ms")
            assertTrue(waitedMillis < 30_000, "the wait has to be bounded, waited $waitedMillis ms")
        } finally {
            // The task ignores the interrupt, so only the test can let it go. The
            // release has to happen whatever the assertions say: an assertion that
            // fails early would otherwise leave a thread of the scope running, and
            // the leak would outlive the test that found the defect.
            task.release.countDown()
        }
    }
}

/**
 * A task the scope owns that only an interrupt can end.
 *
 * It blocks the thread it runs on, so the cancellation of the scope cannot end
 * it: the thread has to be interrupted. After the interrupt it stays alive
 * until the test releases it, which is what makes "the close returned while
 * the task was still running" something a test can observe.
 */
private class BlockingTask(private val order: AtomicInteger) {
    val started = CountDownLatch(1)
    val interrupted = CountDownLatch(1)
    val release = CountDownLatch(1)
    val finished = CountDownLatch(1)
    val finishedOrder = AtomicInteger()

    fun launchIn(scope: CoroutineScope) {
        scope.launch {
            started.countDown()
            try {
                release.await()
            } catch (interrupt: InterruptedException) {
                interrupted.countDown()
                release.await()
            } finally {
                finishedOrder.set(order.incrementAndGet())
                finished.countDown()
            }
        }
    }
}

/**
 * A task the scope owns that ignores the interrupt that ends it.
 *
 * It is the shape of a task that cannot be stopped: the shutdown asks, the task
 * says no, and the close has to give up at its bound instead of waiting forever.
 */
private class StubbornTask {
    val started = CountDownLatch(1)
    val ignored = AtomicInteger()
    val release = CountDownLatch(1)

    fun launchIn(scope: CoroutineScope) {
        scope.launch {
            started.countDown()
            while (true) {
                try {
                    release.await()
                    break
                } catch (interrupt: InterruptedException) {
                    ignored.incrementAndGet()
                }
            }
        }
    }
}
