@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderType
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.CompletableDeferred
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
            // Cancellation follows the reminders that exist (read under the lock before
            // the delete), not an unconditional per-task call. A member without a reminder
            // row has no alarm to stop — the real scheduler enumerates the same empty set —
            // while the archive itself still commits for every member.
            assertEquals(
                emptyList<TaskId>(),
                fakes.scheduler.cancelledTasks,
                "a series member with no reminder row has no alarm to cancel",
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

    /**
     * A reminder cannot be created between the cleanup and the archive of the series.
     *
     * The members are read, their reminders are cleaned and the series is archived under
     * one lock. A reminder written for a member that is still active — by the reminder
     * sheet, by a calendar sync — would otherwise land in the gap between the cleanup and
     * the archive and outlive the series.
     *
     * The test holds the archive open and asks another owner to create a reminder for a
     * member in that window; the write has to wait for the archive to finish.
     */
    @Test
    fun `a reminder cannot be created between the cleanup and the archive of the series`() =
        runTest {
            val archiveStarted = CompletableDeferred<Unit>()
            val releaseArchive = CompletableDeferred<Unit>()
            val fakes =
                SlotFakes(
                    taskRepository = { user -> SlowArchiveSeriesRepository(user, archiveStarted, releaseArchive) },
                )
            val source = TaskSource(task("t1", seriesId = series).copy(dueDate = DUE))
            fakes.taskRepo.seed(task("t1", seriesId = series), task("t2", seriesId = series))
            val slot = slot(fakes, backgroundScope)
            val reminders = reminderSlot(fakes, source, backgroundScope)
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.DeleteSeries)
            runCurrent()
            assertTrue(archiveStarted.isCompleted, "the series is inside the archive")

            reminders.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "the reminder must not be written while the archive holds the lock",
            )
            assertTrue(
                fakes.scheduler.scheduled.isEmpty(),
                "no alarm may be armed for a member of a series that is leaving the active lists",
            )

            releaseArchive.complete(Unit)
            runCurrent()

            listOf("t1", "t2").forEach { id ->
                assertNotNull(
                    fakes.taskRepo.tasks.value[id]
                        ?.archivedAt,
                    "the member itself is archived",
                )
            }
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "no reminder is left behind for the archived series",
            )
            assertTrue(fakes.scheduler.scheduled.isEmpty())
        }

    /**
     * The undo puts the members back; their reminders stay gone.
     *
     * The reminders were removed on purpose, and re-arming them silently would deliver
     * notifications for occurrences the user has already been reminded about.
     */
    @Test
    fun `the undo restores the series but not its reminders`() =
        runTest {
            val fakes = SlotFakes()
            fakes.taskRepo.seed(task("t1", seriesId = series), task("t2", seriesId = series))
            fakes.reminderRepo.seed(reminder("t1"), reminder("t2"))
            val slot = slot(fakes, backgroundScope)
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.DeleteSeries)
            runCurrent()
            slot.onIntent(TaskDetailIntent.Domain.RestoreSeries(listOf(TaskId("t1"), TaskId("t2"))))
            runCurrent()

            listOf("t1", "t2").forEach { id ->
                assertNull(
                    fakes.taskRepo.tasks.value[id]
                        ?.archivedAt,
                    "the member is back in the active lists",
                )
            }
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "the removed reminders do not come back with the series",
            )
        }
}

/**
 * A task repository whose series archive can be held open, and whose read does not see a
 * task that has left the active lists.
 */
private class SlowArchiveSeriesRepository(
    explicitCurrentUser: ProfileAwareCurrentUser,
    private val archiveStarted: CompletableDeferred<Unit>,
    private val releaseArchive: CompletableDeferred<Unit>,
) : FakeTaskRepository(explicitCurrentUser = explicitCurrentUser) {
    override suspend fun get(id: TaskId): Task? = super.get(id)?.takeIf { it.archivedAt == null }

    override suspend fun archiveSeries(seriesId: TaskSeriesId): Result<List<TaskId>> {
        archiveStarted.complete(Unit)
        releaseArchive.await()
        return super.archiveSeries(seriesId)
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
