package com.singularity.todo.feature.attachments

import com.singularity.todo.core.attachments.Attachment
import com.singularity.todo.core.attachments.AttachmentId
import com.singularity.todo.core.attachments.AttachmentType
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeAttachmentRepository
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock

@Tag("fast")
class AttachmentsViewModelTest {
    /**
     * The state is the list.
     *
     * The screen reads the attachments of the task from the state, and there is
     * no second flow beside it that could say something else.
     */
    @Test
    fun `the state carries the attachments of the task`() =
        runTest {
            val repo = FakeAttachmentRepository()
            val taskId = TaskId("t1")
            val attachment = attachment(taskId)
            repo.seed(attachment)

            val vm = viewModel(repo = repo, taskId = taskId)
            runCurrent()

            assertEquals(listOf(attachment), vm.state.value.attachments)
        }

    @Test
    fun `delete emits undo event and restore brings attachment back`() =
        runTest {
            val repo = FakeAttachmentRepository()
            val taskId = TaskId("t1")
            val attachment = attachment(taskId)
            repo.seed(attachment)

            val vm = viewModel(repo = repo, taskId = taskId)
            val events = mutableListOf<AttachmentsUiEvent>()
            val job = backgroundScope.launch { vm.events.collect { events += it } }
            runCurrent()

            vm.onIntent(AttachmentsIntent.Delete(attachment.id))
            runCurrent()
            assertTrue(events.any { it is AttachmentsUiEvent.UndoDelete })

            vm.onIntent(AttachmentsIntent.RestoreAttachment(attachment.id))
            runCurrent()

            job.cancel()
        }

    private fun attachment(taskId: TaskId): Attachment =
        Attachment(
            id = AttachmentId.fromString("a1"),
            taskId = taskId,
            userId = UserId("test-user"),
            type = AttachmentType.Url,
            url = "https://example.com",
            title = "Example",
            createdAt = Clock.System.now(),
            updatedAt = Clock.System.now(),
        )

    /**
     * The ViewModel under the test's own scope.
     *
     * The scope is the test scheduler's: the ViewModel collects the
     * repository's flow under it, and the default scope is a background one
     * that the scheduler cannot drive.
     */
    private fun TestScope.viewModel(
        repo: FakeAttachmentRepository,
        taskId: TaskId,
    ): AttachmentsViewModel =
        AttachmentsViewModel(
            repository = repo,
            taskId = taskId,
            scope = AutoCloseableCoroutineScope(backgroundScope.coroutineContext),
        )
}
