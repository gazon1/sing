@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The writer orders the writes of one target by the moment they were *asked for*.
 *
 * ## Why the order is not the order the writes start in
 *
 * A task's draft is written twice: by the debounce that follows a keystroke, and
 * by the flush that the entry's disposal asks for. The flush carries the value the
 * person typed; a detail opened again right afterwards carries a newer one.
 *
 * The flush rides the writer's own scope, and a scope's coroutine begins when the
 * dispatcher gets to it. So the flush can start *after* the newer edit has already
 * been written — and if it lands last, the older value wins and the newer edit is
 * gone. That is the defect the queue is there to prevent, and a queue that orders
 * by *acquisition* cannot prevent it: the acquisition order is the dispatcher's
 * choice, not the order the writes were asked for.
 *
 * So the place in the queue is taken synchronously, on the thread that asks for
 * the write. These tests drive the two schedulers separately to make the two
 * orders differ: the write asked for first runs last, and the write asked for
 * second runs first.
 */
@Tag("fast")
@Epic("Tasks")
@Feature("Presentation")
class TaskDetailDraftWriterTest {
    @Test
    fun `the write asked for first lands first even when it starts last`() =
        runTest {
            val writerScheduler = TestCoroutineScheduler()
            val newerScheduler = TestCoroutineScheduler()
            val writerScope = CoroutineScope(StandardTestDispatcher(writerScheduler) + Job())
            val newerScope = CoroutineScope(StandardTestDispatcher(newerScheduler) + Job())
            val writer = TaskDetailDraftWriter(writerScope)
            val written = mutableListOf<String>()

            // The flush is asked for first — and its scope is busy, so the coroutine
            // that carries it does not start yet.
            writer.launch(TARGET) { written += "older" }

            // The newer edit is asked for second, on a scope that runs right away.
            writer.launchOn(TARGET, newerScope) { written += "newer" }

            newerScheduler.runCurrent()
            assertEquals(
                emptyList(),
                written,
                "the newer edit must wait for the older one, however late the older one starts",
            )

            // The older write finally starts; the newer one follows it.
            writerScheduler.runCurrent()
            newerScheduler.runCurrent()

            assertEquals(
                listOf("older", "newer"),
                written,
                "the writes must land in the order they were asked for, not the order they started in",
            )

            writerScope.cancel()
            newerScope.cancel()
        }

    @Test
    fun `a write of another target does not wait for this one`() =
        runTest {
            val scheduler = TestCoroutineScheduler()
            val scope = CoroutineScope(StandardTestDispatcher(scheduler) + Job())
            val writer = TaskDetailDraftWriter(scope)
            val written = mutableListOf<String>()
            val gate = CompletableDeferred<Unit>()

            // The first write holds the queue of its target at the gate.
            writer.launch(TARGET) {
                gate.await()
                written += "t1"
            }
            scheduler.runCurrent()

            // A write of another target is not behind it.
            writer.launch(OTHER_TARGET) { written += "t2" }
            scheduler.runCurrent()

            assertEquals(
                listOf("t2"),
                written,
                "a write of another target must not wait for this one",
            )

            gate.complete(Unit)
            scheduler.runCurrent()

            assertEquals(listOf("t2", "t1"), written)

            scope.cancel()
        }

    @Test
    fun `a write that dies before it runs does not hold the queue`() =
        runTest {
            val scheduler = TestCoroutineScheduler()
            val writerScope = CoroutineScope(StandardTestDispatcher(scheduler) + Job())
            val screenScope = CoroutineScope(StandardTestDispatcher(scheduler) + Job())
            val writer = TaskDetailDraftWriter(writerScope)
            val written = mutableListOf<String>()

            // A write of the screen's scope, queued but not started.
            writer.launchOn(TARGET, screenScope) { written += "cancelled" }
            // The screen goes away before the write ran.
            screenScope.cancel()
            scheduler.runCurrent()

            // The next write of the same target goes through.
            writer.launch(TARGET) { written += "later" }
            scheduler.runCurrent()

            assertEquals(
                listOf("later"),
                written,
                "a write that died must not hold the queue: the next write has to go",
            )

            writerScope.cancel()
        }

    /**
     * A write that fails must not hold the queue.
     *
     * The repository can refuse a write — the device is offline, the row was deleted
     * elsewhere. The queue has to let the next write of the same task through anyway,
     * or every later edit of that task is stranded behind the failure.
     */
    @Test
    fun `a write that fails does not hold the queue`() =
        runTest {
            val scheduler = TestCoroutineScheduler()
            // The supervisor is what keeps the failed write from cancelling the scope
            // it ran on — and with it the write that comes after it.
            val scope =
                CoroutineScope(
                    StandardTestDispatcher(scheduler) + SupervisorJob() + CoroutineExceptionHandler { _, _ -> },
                )
            val writer = TaskDetailDraftWriter(scope)
            val written = mutableListOf<String>()

            // The first write fails at the repository.
            writer.launch(TARGET) { error("the repository refused the write") }
            scheduler.runCurrent()

            // The next write of the same target goes through.
            writer.launch(TARGET) { written += "later" }
            scheduler.runCurrent()

            assertEquals(
                listOf("later"),
                written,
                "a failed write must not hold the queue: the next write has to go",
            )

            scope.cancel()
        }

    /**
     * A write that dies keeps its place until the write before it is done.
     *
     * Three details of one task, asked for in that order: the first one's flush is
     * held at the repository, the second one's write is cancelled with its screen,
     * and the third one is asked for last.
     *
     * The second write writes nothing, so it is tempting to let the third one past it
     * right away. But the first write is still running, and the third one would then
     * land *before* it: the older value would arrive last and undo the newer edit.
     *
     * So the dead write keeps its place until the write before it is done, and the
     * third write waits for the first.
     */
    @Test
    fun `a write that dies does not let a newer one overtake a write that is still running`() =
        runTest {
            val scheduler = TestCoroutineScheduler()
            val writerScope = CoroutineScope(StandardTestDispatcher(scheduler) + Job())
            val screenScope = CoroutineScope(StandardTestDispatcher(scheduler) + Job())
            val writer = TaskDetailDraftWriter(writerScope)
            val written = mutableListOf<String>()
            val gate = CompletableDeferred<Unit>()

            // The flush of the first detail holds the row at the repository.
            writer.launch(TARGET) {
                gate.await()
                written += "older"
            }
            scheduler.runCurrent()

            // The second detail's write is queued behind it — and then its screen goes.
            writer.launchOn(TARGET, screenScope) { written += "cancelled" }
            screenScope.cancel()
            scheduler.runCurrent()

            // The third detail asks for its write.
            writer.launch(TARGET) { written += "newer" }
            scheduler.runCurrent()

            assertEquals(
                emptyList(),
                written,
                "the newer write must not overtake the write that is still running",
            )

            // The held write is released, and the newer one follows it.
            gate.complete(Unit)
            scheduler.runCurrent()
            scheduler.runCurrent()

            assertEquals(
                listOf("older", "newer"),
                written,
                "the writes must land in the order they were asked for",
            )

            writerScope.cancel()
        }
}

/** The target the writes of one task share. */
private const val TARGET = "task:t1"

/** Another task's target — a different row, a different queue. */
private const val OTHER_TARGET = "task:t2"
