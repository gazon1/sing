@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderType
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.test.fakes.FakeReminderRepository
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * A series that leaves the active lists takes its reminders with it.
 *
 * `TaskWriter.archiveSeries()` archives the members through the task dao, and the task
 * dao soft-deletes task rows and knows nothing about the reminder store. So the series
 * used to go away with its reminders still armed and deliverable — the reminder rows
 * stayed, the alarms stayed, and a task the user can no longer see in the active lists
 * still produced a notification.
 *
 * The cleanup therefore happens before the archive, for every member as the repository
 * lists it now, and a cleanup that fails stops the archive: a series that went away while
 * its reminders stayed behind is a set of reminders the user can neither see nor remove.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
@Epic("Tasks")
@Feature("Presentation")
class TaskLifecycleSlotSeriesReminderCleanupTest {
    private val series = TaskSeriesId("s1")

    private fun slot(
        fakes: SlotFakes,
        scope: CoroutineScope,
        onError: (String) -> Unit = {},
    ) = TaskLifecycleSlot(
        core = fakes.core(),
        scheduling = fakes.scheduling(),
        scope = testSlotScope(scope),
        taskFlow = TaskSource(task("t1", seriesId = series)).state,
        onError = onError,
        onUndoDelete = {},
        onUndoDeleteSeries = {},
        onUndoArchive = {},
        onNavigateBack = {},
        onSaved = {},
    )

    private fun reminder(taskId: String) =
        Reminder(
            id = ReminderId("r-" + taskId),
            taskId = TaskId(taskId),
            userId = TEST_USER,
            type = ReminderType.Gentle,
            offsetMinutes = -15,
            fireAt = Instant.parse("2026-01-15T12:01:00Z").toEpochMilliseconds(),
            recurringPattern = null,
        )

    /** Every member of the series, with a reminder of its own. */
    @Test
    fun `archiving a series removes the reminders of every member`() =
        runTest {
            val fakes = SlotFakes()
            fakes.taskRepo.seed(task("t1", seriesId = series), task("t2", seriesId = series))
            fakes.reminderRepo.seed(reminder("t1"), reminder("t2"))
            val slot = slot(fakes, backgroundScope)
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.DeleteSeries)
            runCurrent()

            assertEquals(
                listOf(TaskId("t1"), TaskId("t2")),
                fakes.scheduler.cancelledTasks,
                "every member's alarm must be stopped",
            )
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "the reminder rows must go with the series; archiving a task row does not touch them",
            )
            listOf("t1", "t2").forEach { id ->
                assertNotNull(
                    fakes.taskRepo.tasks.value[id]
                        ?.archivedAt,
                    "the member itself is archived",
                )
            }
        }

    /** A series without reminders is archived the ordinary way. */
    @Test
    fun `a series without reminders is archived`() =
        runTest {
            val fakes = SlotFakes()
            fakes.taskRepo.seed(task("t1", seriesId = series), task("t2", seriesId = series))
            val slot = slot(fakes, backgroundScope)
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.DeleteSeries)
            runCurrent()

            assertNotNull(
                fakes.taskRepo.tasks.value["t1"]
                    ?.archivedAt,
            )
            assertNotNull(
                fakes.taskRepo.tasks.value["t2"]
                    ?.archivedAt,
            )
            assertEquals(
                listOf(TaskId("t1"), TaskId("t2")),
                fakes.scheduler.cancelledTasks,
                "every member's alarm is asked to stop, row or no row",
            )
        }

    /**
     * A cleanup that fails keeps the series: a series that went away while its reminder
     * rows stayed behind is a set of reminders the user can neither see nor remove.
     */
    @Test
    fun `a failed reminder cleanup keeps the series`() =
        runTest {
            val fakes = SlotFakes()
            fakes.taskRepo.seed(task("t1", seriesId = series), task("t2", seriesId = series))
            fakes.reminderRepo.seed(reminder("t1"), reminder("t2"))
            fakes.reminderRepo.deleteByTaskOverride = Result.failure(IllegalStateException("disk is full"))
            val errors = mutableListOf<String>()
            val slot = slot(fakes, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.DeleteSeries)
            runCurrent()

            assertEquals(listOf("Failed to delete the series"), errors)
            assertNull(
                fakes.taskRepo.tasks.value["t1"]
                    ?.archivedAt,
                "the series must stay where the user can try again",
            )
            assertNull(
                fakes.taskRepo.tasks.value["t2"]
                    ?.archivedAt,
            )
        }

    /**
     * A cleanup that fails for one member still does what it can for the others, and
     * still keeps the series: the member whose rows could not be deleted would
     * otherwise be archived with its reminder armed and deliverable.
     */
    @Test
    fun `a partial cleanup failure removes what it can and keeps the series`() =
        runTest {
            val fakes =
                SlotFakes(
                    reminderRepository = { user -> FailingForOneTaskReminderRepository(user, TaskId("t2")) },
                )
            fakes.taskRepo.seed(task("t1", seriesId = series), task("t2", seriesId = series))
            fakes.reminderRepo.seed(reminder("t1"), reminder("t2"))
            val errors = mutableListOf<String>()
            val slot = slot(fakes, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.DeleteSeries)
            runCurrent()

            assertEquals(listOf("Failed to delete the series"), errors)
            val left =
                fakes.reminderRepo.reminders.value.values
                    .map { it.taskId }
            assertEquals(
                listOf(TaskId("t2")),
                left,
                "the member that could be cleaned is cleaned; the one that failed keeps its row",
            )
            assertNull(
                fakes.taskRepo.tasks.value["t1"]
                    ?.archivedAt,
                "the series must stay where the user can try again",
            )
            assertNull(
                fakes.taskRepo.tasks.value["t2"]
                    ?.archivedAt,
            )
        }
}

/** A reminder store that refuses to delete the rows of one task and works for the others. */
private class FailingForOneTaskReminderRepository(
    currentUser: ProfileAwareCurrentUser,
    private val failingTaskId: TaskId,
) : FakeReminderRepository(currentUser = currentUser) {
    override suspend fun deleteByTask(taskId: TaskId): Result<Unit> =
        if (taskId == failingTaskId) {
            Result.failure(IllegalStateException("disk is full"))
        } else {
            super.deleteByTask(taskId)
        }
}
