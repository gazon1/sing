package com.singularity.todo.feature.proposals

import com.singularity.todo.feature.proposals.domain.usecase.ProposalDispatch
import com.singularity.todo.feature.proposals.domain.usecase.ProposalPlan
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderType
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeChecklistRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeTagsRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.FakeTimeTrackingRepository
import com.singularity.todo.test.fakes.TestUsers
import com.singularity.todo.test.fakes.testReminderCleanup
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A task deleted by a proposal takes its reminders with it.
 *
 * `softDelete` writes the task row and touches nothing in the reminder store, so a
 * delete that only wrote the task row left the reminder row behind — armed,
 * deliverable, and attached to a task the user can no longer see.
 */
@Tag("fast")
class ProposalDispatchReminderCleanupTest {
    private val clock = FakeClock()
    private val user = TestUsers.DEFAULT
    private val taskId = TaskId("t1")

    private val tasks = FakeTaskRepository()
    private val projects = FakeProjectsRepository()
    private val reminders = FakeReminderRepository()

    private val dispatch =
        ProposalDispatch(
            tasks = tasks,
            tags = FakeTagsRepository(),
            checklist = FakeChecklistRepository(),
            timeTracking = FakeTimeTrackingRepository(clock),
            notes = FakeNotesRepository(),
            projects = projects,
            deleteProject =
                com.singularity.todo.feature.projects.domain.usecase
                    .DeleteProjectUseCase(projects, tasks),
            clock = clock,
            reminderCleanup = testReminderCleanup(reminderRepo = reminders),
        )

    @Test
    fun `a deleted task takes its reminders with it`() =
        runTest {
            reminders.seed(
                Reminder(
                    id = ReminderId("r1"),
                    taskId = taskId,
                    userId = user,
                    type = ReminderType.Gentle,
                    offsetMinutes = -10,
                    fireAt = 1_000L,
                    recurringPattern = null,
                ),
            )

            dispatch.dispatch(ProposalPlan.DeleteTask(taskId, reason = null), user)

            assertEquals(
                0,
                reminders.reminders.value.size,
                "the reminder row of the deleted task is gone",
            )
        }
}
