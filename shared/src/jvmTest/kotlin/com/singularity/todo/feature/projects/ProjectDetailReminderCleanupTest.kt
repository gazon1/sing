package com.singularity.todo.feature.projects

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.state.ProjectDetailIntent
import com.singularity.todo.feature.projects.domain.usecase.CloseProjectUseCase
import com.singularity.todo.feature.projects.domain.usecase.DeleteProjectUseCase
import com.singularity.todo.feature.projects.domain.usecase.ProjectWriteCoordinator
import com.singularity.todo.feature.projects.domain.usecase.UpdateProjectUseCase
import com.singularity.todo.feature.projects.presentation.FakePreferencesDataStore
import com.singularity.todo.feature.projects.presentation.RecentEmojiStore
import com.singularity.todo.feature.projects.presentation.viewmodel.ProjectDetailViewModel
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderType
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.usecase.CreateTaskUseCase
import com.singularity.todo.feature.tasks.domain.usecase.UpdateTaskUseCase
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotificationsSettingsRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProfileRepository
import com.singularity.todo.test.fakes.FakeProjectRemindersRepository
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeTagGroupRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.FakeUnitOfWork
import com.singularity.todo.test.fakes.testReminderCleanup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * A task deleted from the project screen takes its reminders with it.
 *
 * `softDelete` writes the task row and touches nothing in the reminder store, so a
 * delete that only wrote the task row left the reminder row behind — armed,
 * deliverable, and attached to a task the user can no longer see in the project.
 */
@Tag("fast")
class ProjectDetailReminderCleanupTest {
    private val testUserId = UserId("test-user")
    private val now = Instant.fromEpochMilliseconds(1_767_225_600_000)
    private val projects = FakeProjectsRepository()
    private val tasks = FakeTaskRepository()
    private val currentUser =
        FakeProfileAwareCurrentUser(
            FakeAuthRepository(
                initialSession =
                    com.singularity.todo.core.auth.Session
                        .Anonymous(testUserId),
            ),
            FakeProfileRepository(),
        )
    private val reminders = FakeReminderRepository()

    @Test
    fun `deleting a task takes its reminders with it`() =
        runTest {
            val task =
                Task(
                    id = TaskId("t1"),
                    title = "Ship it",
                    projectId = ProjectId("p1"),
                    userId = testUserId,
                    createdAt = now,
                    updatedAt = now,
                )
            tasks.seed(task)
            projects.seed(
                Project(
                    id = ProjectId("p1"),
                    name = "Test Project",
                    color = 0xFF2196F3.toInt(),
                    description = null,
                    icon = null,
                    parentId = null,
                    isDeleted = false,
                    createdAt = now,
                    updatedAt = now,
                    userId = testUserId,
                ),
            )
            reminders.seed(
                Reminder(
                    id = ReminderId("r1"),
                    taskId = task.id,
                    userId = testUserId,
                    type = ReminderType.Gentle,
                    offsetMinutes = -10,
                    fireAt = 1_000L,
                    recurringPattern = null,
                ),
            )
            val vm = viewModel(backgroundScope)
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(ProjectDetailIntent.Domain.DeleteTask(task.id))
            advanceUntilIdle()
            runCurrent()

            assertEquals(
                0,
                reminders.reminders.value.size,
                "the reminder row of the deleted task is gone",
            )
        }

    private fun viewModel(scope: CoroutineScope): ProjectDetailViewModel {
        val clock = FakeClock(now)
        val coordinator = ProjectWriteCoordinator(scope)
        return ProjectDetailViewModel(
            projectId = ProjectId("p1"),
            projectRepo = projects,
            taskRepo = tasks,
            tagGroupRepo = FakeTagGroupRepository(currentUser),
            deleteProject = DeleteProjectUseCase(projects, tasks),
            closeProject =
                CloseProjectUseCase(
                    projectRepo = projects,
                    taskRepo = tasks,
                    clock = clock,
                    unitOfWork = FakeUnitOfWork(),
                    coordinator = coordinator,
                ),
            updateProject = UpdateProjectUseCase(projects, clock, coordinator),
            updateTask = UpdateTaskUseCase(tasks, clock),
            createTaskUseCase = CreateTaskUseCase(tasks, clock, currentUser),
            projectReminders = FakeProjectRemindersRepository(),
            reminderCleanup = testReminderCleanup(reminderRepo = reminders),
            notificationsSettings = FakeNotificationsSettingsRepository(),
            recentEmojiStore = RecentEmojiStore(FakePreferencesDataStore(), scope = scope),
            clock = clock,
            scope = AutoCloseableCoroutineScope(scope.coroutineContext),
            writeCoordinator = coordinator,
        )
    }
}
