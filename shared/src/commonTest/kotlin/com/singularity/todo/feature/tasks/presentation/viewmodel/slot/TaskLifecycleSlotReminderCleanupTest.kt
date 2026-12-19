@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import co.touchlab.kermit.loggerConfigInit
import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderCancelOutcome
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderType
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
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

    /**
     * A reminder cannot be created between the cleanup and the soft delete.
     *
     * The cleanup and the soft delete are one critical section: a reminder written in the
     * gap between them would belong to a task that has left the active lists, and its
     * alarm would still fire for it.
     *
     * The test holds the soft delete open — the write is suspended, the lock is held — and
     * asks another owner, the reminder sheet, to create a reminder for the task that is
     * on its way out. The sheet has to wait: it may not write a row and may not arm an
     * alarm while the delete is in flight. Nothing here waits for a clock or a delay:
     * the write is held open by a latch the test releases itself.
     */
    @Test
    fun `a reminder cannot be created between the cleanup and the soft delete`() =
        runTest {
            val archiveStarted = CompletableDeferred<Unit>()
            val releaseArchive = CompletableDeferred<Unit>()
            val fakes =
                SlotFakes(
                    taskRepository = { user -> SlowSoftDeleteRepository(user, archiveStarted, releaseArchive) },
                )
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            source.state.value?.let { fakes.taskRepo.seed(it) }
            val slot = slot(fakes, source, backgroundScope)
            val reminders = reminderSlot(fakes, source, backgroundScope)
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.Delete)
            runCurrent()
            assertTrue(archiveStarted.isCompleted, "the delete is inside the soft delete")

            reminders.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "the reminder must not be written while the delete holds the lock",
            )
            assertTrue(
                fakes.scheduler.scheduled.isEmpty(),
                "no alarm may be armed for a task that is leaving the active lists",
            )

            releaseArchive.complete(Unit)
            runCurrent()

            assertNotNull(
                fakes.taskRepo.tasks.value["t1"]
                    ?.archivedAt,
                "the task is archived",
            )
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "no reminder is left behind for the archived task",
            )
            assertTrue(fakes.scheduler.scheduled.isEmpty())
        }

    /**
     * The undo puts the task back; the reminders stay gone.
     *
     * The reminders were removed on purpose, and re-arming them silently would deliver a
     * notification for an occurrence the user has already been reminded about.
     */
    @Test
    fun `the undo restores the task but not its reminders`() =
        runTest {
            val fakes = SlotFakes()
            fakes.taskRepo.seed(task("t1"))
            fakes.reminderRepo.seed(reminder())
            val slot = slot(fakes, TaskSource(task("t1")), backgroundScope)
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.Delete)
            runCurrent()
            slot.onIntent(TaskDetailIntent.Domain.Restore)
            runCurrent()

            assertNull(
                fakes.taskRepo.tasks.value["t1"]
                    ?.archivedAt,
                "the task is back in the active lists",
            )
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "the removed reminders do not come back with the task",
            )
        }

    /**
     * The lifecycle path answers to the shared cleanup policy, and so it diagnoses what
     * the policy says is worth diagnosing.
     *
     * An unconfirmed cancellation is the one case where the platform and the database
     * disagree: the alarm may still be armed, and the row is gone anyway. The rule —
     * remove the rows anyway — lives in the shared cleanup, and so does the log line that
     * records the disagreement. A second copy of the rule in this slot would either keep
     * the rows or lose the diagnosis; the test pins the diagnosis.
     */
    @Test
    fun `an unconfirmed cancellation in the lifecycle path is diagnosed`() =
        runTest {
            val writer = CapturingLogWriter()
            val fakes =
                SlotFakes(
                    reminderCleanupLogger = Logger(loggerConfigInit(writer), "TaskReminderCleanup"),
                )
            fakes.taskRepo.seed(task("t1"))
            fakes.reminderRepo.seed(reminder())
            fakes.scheduler.cancelOutcome = ReminderCancelOutcome.Unconfirmed("no user manager")
            val slot = slot(fakes, TaskSource(task("t1")), backgroundScope)
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.Delete)
            runCurrent()

            val warning =
                writer.entries
                    .firstOrNull { it.severity == Severity.Warn }
            assertNotNull(warning, "the unconfirmed cancellation is recorded: ${writer.entries}")
            assertTrue(
                warning.message.contains("t1"),
                "the warning names the task: ${warning.message}",
            )
            assertTrue(
                warning.message.contains("no user manager"),
                "the warning carries the platform's own words: ${warning.message}",
            )
        }
}

/** Captures what the cleanup logs, so the diagnosis can be asserted. */
private class CapturingLogWriter : LogWriter() {
    data class Entry(val severity: Severity, val message: String, val tag: String)

    val entries: MutableList<Entry> = mutableListOf()

    override fun log(
        severity: Severity,
        message: String,
        tag: String,
        throwable: Throwable?,
    ) {
        entries += Entry(severity, message, tag)
    }
}

/**
 * A task repository whose soft delete can be held open, and whose read does not see a
 * task that has left the active lists.
 *
 * The read is the active-list view of a task: a task the user can no longer see is not a
 * task the reminder sheet can remind about. The soft delete is held open so a test can
 * look at the window between the cleanup and the write.
 */
private class SlowSoftDeleteRepository(
    explicitCurrentUser: ProfileAwareCurrentUser,
    private val archiveStarted: CompletableDeferred<Unit>,
    private val releaseArchive: CompletableDeferred<Unit>,
) : FakeTaskRepository(explicitCurrentUser = explicitCurrentUser) {
    override suspend fun get(id: TaskId): Task? = super.get(id)?.takeIf { it.archivedAt == null }

    override suspend fun softDelete(id: TaskId): Result<Unit> {
        archiveStarted.complete(Unit)
        releaseArchive.await()
        return super.softDelete(id)
    }
}
