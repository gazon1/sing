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
import kotlin.test.assertTrue

/**
 * The writer owns the writes of the task detail's draft.
 *
 * Two properties matter: the write outlives the caller that asked for it — a write that
 * rode the screen's scope would be cancelled by the very disposal that asks for it
 * (#3292) — and the writes of one target land in the order they were asked for, so a
 * delayed flush cannot land after a newer edit.
 *
 * The queue behind the writer has its own tests; these are the writer's own contract.
 */
@Tag("fast")
@Epic("Tasks")
@Feature("Presentation")
class TaskDetailDraftWriterTest {
    @Test
    fun `the write outlives the caller that asked for it`() =
        runTest {
            val scheduler = TestCoroutineScheduler()
            val writerScope = CoroutineScope(StandardTestDispatcher(scheduler) + Job())
            val callerScope = CoroutineScope(StandardTestDispatcher(scheduler) + Job())
            val writer = TaskDetailDraftWriter(writerScope)
            val written = mutableListOf<String>()

            val write = writer.async(TARGET) { written += "written" }

            // The entry is gone before the write could run: the write belongs to the
            // writer, not to the screen that asked for it.
            callerScope.cancel()
            scheduler.runCurrent()

            assertEquals(listOf("written"), written, "the write must land without the caller")
            assertTrue(write.isCompleted)

            writerScope.cancel()
        }

    @Test
    fun `a write of one target waits for the write asked for before it`() =
        runTest {
            val scheduler = TestCoroutineScheduler()
            val scope = CoroutineScope(StandardTestDispatcher(scheduler) + Job())
            val writer = TaskDetailDraftWriter(scope)
            val written = mutableListOf<String>()
            val gate = CompletableDeferred<Unit>()

            // The first write holds the queue of its target at the gate.
            writer.async(TARGET) {
                gate.await()
                written += "older"
            }
            scheduler.runCurrent()

            writer.async(TARGET) { written += "newer" }
            scheduler.runCurrent()

            assertEquals(
                emptyList(),
                written,
                "the newer write must wait for the older one",
            )

            gate.complete(Unit)
            scheduler.runCurrent()

            assertEquals(listOf("older", "newer"), written)

            scope.cancel()
        }

    @Test
    fun `a write of another target does not wait for this one`() =
        runTest {
            val scheduler = TestCoroutineScheduler()
            val scope = CoroutineScope(StandardTestDispatcher(scheduler) + Job())
            val writer = TaskDetailDraftWriter(scope)
            val written = mutableListOf<String>()
            val gate = CompletableDeferred<Unit>()

            writer.async(TARGET) {
                gate.await()
                written += "t1"
            }
            scheduler.runCurrent()

            writer.async(OTHER_TARGET) { written += "t2" }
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
            writer.async(TARGET) { error("the repository refused the write") }
            scheduler.runCurrent()

            // The next write of the same target goes through.
            writer.async(TARGET) { written += "later" }
            scheduler.runCurrent()

            assertEquals(
                listOf("later"),
                written,
                "a failed write must not hold the queue: the next write has to go",
            )

            scope.cancel()
        }
}

/** The target the writes of one task share. */
private const val TARGET = "task:t1"

/** Another task's target — a different row, a different queue. */
private const val OTHER_TARGET = "task:t2"
