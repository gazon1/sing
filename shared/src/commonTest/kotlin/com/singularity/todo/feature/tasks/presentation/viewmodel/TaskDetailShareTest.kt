@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.viewmodel

import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.feature.tasks.domain.logic.TaskShareText
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskDetailUiEvent
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.SlotFakes
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TEST_USER
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskDraftWriter
import com.singularity.todo.test.fakes.FakeSharePort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The task detail's share: the whole task, and the outcome the platform reports.
 *
 * The task detail is the second place a task is shared from, and it is the place a
 * title-only projection would hurt most: the description is the text the user
 * wrote, and it is not on the row the agenda shows.
 */
@Tag("fast")
class TaskDetailShareTest {
    private fun coordinator(
        fakes: SlotFakes,
        scope: CoroutineScope,
        sharePort: FakeSharePort,
    ) = TaskDetailCoordinator(
        deps = fakes.deps().copy(sharePort = sharePort),
        taskId = TaskId("t1"),
        crashReporter = NoOpCrashReportingPort(),
        scope = testScope(scope),
        writer = TaskDraftWriter(scope),
    )

    private val task =
        Task(
            id = TaskId("t1"),
            title = "Buy milk",
            description = "The shop on the corner",
            userId = TEST_USER,
            createdAt = NOW,
            updatedAt = NOW,
        )

    @Test
    fun `the share hands over the task's own text, description and all`() =
        runTest {
            val fakes = SlotFakes()
            fakes.taskRepo.seed(task)
            val sharePort = FakeSharePort()
            val vm = coordinator(fakes, backgroundScope, sharePort)
            runCurrent()

            vm.onIntent(TaskDetailIntent.Domain.Share)
            runCurrent()

            val shared = sharePort.lastShare
            assertNotNull(shared, "the share row did not reach the platform's share")
            assertEquals("Buy milk", shared.first, "the subject is the task's own title")
            assertEquals(
                TaskShareText.of(task),
                shared.second,
                "the shared text is the task's own text, not the title the screen shows",
            )
            assertTrue(
                shared.second.contains("The shop on the corner"),
                "the description is the text the user wrote; shared=${shared.second}",
            )
        }

    @Test
    fun `the outcome of the share is reported as it is`() =
        runTest {
            val fakes = SlotFakes()
            fakes.taskRepo.seed(task)
            val sharePort = FakeSharePort(com.singularity.todo.core.files.ShareOutcome.CopiedToClipboard)
            val vm = coordinator(fakes, backgroundScope, sharePort)
            val events = mutableListOf<TaskDetailUiEvent>()
            backgroundScope.launch { vm.events.collect { events += it } }
            runCurrent()

            vm.onIntent(TaskDetailIntent.Domain.Share)
            runCurrent()

            val finished = events.filterIsInstance<TaskDetailUiEvent.ShareFinished>().singleOrNull()
            assertNotNull(finished, "the outcome of the share is reported: $events")
            assertEquals(
                com.singularity.todo.core.files.ShareOutcome.CopiedToClipboard,
                finished.outcome,
                "the outcome is reported as it is, not as a success",
            )
        }

    private companion object {
        val NOW: Instant = Instant.parse("2026-01-15T12:00:00Z")
    }
}
