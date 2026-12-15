@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderCancelOutcome
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderType
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Instant
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A task that leaves the active lists takes its reminders with it — the alarm and the row.
 *
 * The task's soft delete hides the task, not its reminders: `softDelete` writes an
 * `archivedAt` on the task row and touches nothing in the reminder store. So a delete
 * that only stopped the alarm would leave the reminder row behind, and the alarm the
 * platform could not confirm as stopped would still have something to deliver.
 *
 * The two halves of the cleanup answer different questions. The row deletion is the one
 * that decides whether the leftover alarm can still deliver: with no row, a stale fire
 * finds nothing and shows nothing. So an *unconfirmed* cancellation is not a reason to
 * keep the rows — that would leave a reminder the user asked to remove armed and able to
 * deliver. A *failed row deletion* is the opposite: the rows are what make the leftover
 * alarm harmless, so the task stays where the user can try again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
@Epic("Tasks")
@Feature("Presentation")
class TaskLifecycleSlotReminderCleanupTest {
    private fun slot(
        fakes: SlotFakes,
        source: TaskSource,
        scope: CoroutineScope,
        onError: (String) -> Unit = {},
    ) = TaskLifecycleSlot(
        core = fakes.core(),
        scheduling = fakes.scheduling(),
        scope = testSlotScope(scope),
        taskFlow = source.state,
        onError = onError,
        onUndoDelete = {},
        onUndoDeleteSeries = {},
        onUndoArchive = {},
        onNavigateBack = {},
        onSaved = {},
    )

    private fun reminder(taskId: String = "t1") =
        Reminder(
            id = ReminderId("r-$taskId"),
            taskId = TaskId(taskId),
            userId = TEST_USER,
            type = ReminderType.Gentle,
            offsetMinutes = -15,
            fireAt = Instant.parse("2026-01-15T12:01:00Z").toEpochMilliseconds(),
            recurringPattern = null,
        )

    @Test
    fun `delete stops the alarms and removes the reminder rows`() =
        runTest {
            val fakes = SlotFakes()
            fakes.taskRepo.seed(task("t1"))
            fakes.reminderRepo.seed(reminder())
            val slot = slot(fakes, TaskSource(task("t1")), backgroundScope)
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.Delete)
            runCurrent()

            assertEquals(listOf(TaskId("t1")), fakes.scheduler.cancelledTasks, "the alarms must be stopped")
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "the reminder row must go with the task; soft delete does not touch it",
            )
            assertNotNull(
                fakes.taskRepo.tasks.value["t1"]
                    ?.archivedAt,
                "the task itself is soft deleted",
            )
        }

    @Test
    fun `archive stops the alarms and removes the reminder rows too`() =
        runTest {
            val fakes = SlotFakes()
            fakes.taskRepo.seed(task("t1"))
            fakes.reminderRepo.seed(reminder())
            val slot = slot(fakes, TaskSource(task("t1")), backgroundScope)
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.Archive)
            runCurrent()

            assertEquals(listOf(TaskId("t1")), fakes.scheduler.cancelledTasks, "the alarms must be stopped")
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "archiving is the same destructive step, so it removes the rows as well",
            )
            assertNotNull(
                fakes.taskRepo.tasks.value["t1"]
                    ?.archivedAt,
            )
        }

    /**
     * The platform did not confirm that the alarm is gone — but the row is what makes a
     * leftover alarm harmless, so the row goes anyway. Keeping it would leave a reminder
     * the user asked to remove, armed and able to deliver.
     */
    @Test
    fun `an unconfirmed cancellation still removes the reminder rows`() =
        runTest {
            val fakes = SlotFakes()
            fakes.taskRepo.seed(task("t1"))
            fakes.reminderRepo.seed(reminder())
            fakes.scheduler.cancelOutcome = ReminderCancelOutcome.Unconfirmed("no user manager")
            val slot = slot(fakes, TaskSource(task("t1")), backgroundScope)
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.Delete)
            runCurrent()

            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "a stale alarm without a row has nothing to deliver",
            )
            assertNotNull(
                fakes.taskRepo.tasks.value["t1"]
                    ?.archivedAt,
                "the delete goes through",
            )
        }

    /**
     * A failed row deletion keeps the task: a task that is gone while its reminder row
     * is still there is a reminder the user can neither see nor remove.
     */
    @Test
    fun `a failed row deletion keeps the task and reports the error`() =
        runTest {
            val fakes = SlotFakes()
            fakes.taskRepo.seed(task("t1"))
            fakes.reminderRepo.seed(reminder())
            fakes.reminderRepo.deleteByTaskOverride = Result.failure(IllegalStateException("disk is full"))
            val errors = mutableListOf<String>()
            val slot = slot(fakes, TaskSource(task("t1")), backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.Delete)
            runCurrent()

            assertEquals(listOf("Delete failed"), errors)
            assertNull(
                fakes.taskRepo.tasks.value["t1"]
                    ?.archivedAt,
                "the task must stay where the user can try again",
            )
            assertEquals(1, fakes.reminderRepo.reminders.value.size, "the row is still there, and so is the task")
            assertNull(slot.state.value.recentlyDeleted, "no undo snapshot for a delete that did not happen")
        }

    @Test
    fun `a failed row deletion keeps the task on archive too`() =
        runTest {
            val fakes = SlotFakes()
            fakes.taskRepo.seed(task("t1"))
            fakes.reminderRepo.seed(reminder())
            fakes.reminderRepo.deleteByTaskOverride = Result.failure(IllegalStateException("disk is full"))
            val errors = mutableListOf<String>()
            val slot = slot(fakes, TaskSource(task("t1")), backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.Archive)
            runCurrent()

            assertEquals(listOf("Archive failed"), errors)
            assertNull(
                fakes.taskRepo.tasks.value["t1"]
                    ?.archivedAt,
            )
        }
}
