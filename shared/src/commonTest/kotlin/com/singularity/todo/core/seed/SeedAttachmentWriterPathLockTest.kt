package com.singularity.todo.core.seed

import com.singularity.todo.core.attachments.Attachment
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeAttachmentAnnotationRepository
import com.singularity.todo.test.fakes.FakeAttachmentRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.MapFileSystem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Tag("fast")
class SeedAttachmentWriterPathLockTest {
    @Test
    fun `the seed holds the path lock from the file write through row creation`() =
        runTest {
            val reachedCreate = CompletableDeferred<Unit>()
            val finishCreate = CompletableDeferred<Unit>()
            val currentUser = FakeProfileAwareCurrentUser()
            val storage = AttachmentStorage(MapFileSystem(), "/attachments")
            val attachments =
                object : FakeAttachmentRepository(currentUser) {
                    override suspend fun create(attachment: Attachment): Result<Attachment> {
                        reachedCreate.complete(Unit)
                        finishCreate.await()
                        return super.create(attachment)
                    }
                }
            val writer =
                SeedAttachmentWriter(
                    attachments = attachments,
                    storage = storage,
                    annotations = FakeAttachmentAnnotationRepository(currentUser),
                    currentUser = currentUser,
                )
            val seeded =
                async {
                    writer.writeTextAttachment(
                        taskId = TaskId.fromString("task-1"),
                        fileName = "note.txt",
                        content = "the text of the note",
                    )
                }

            reachedCreate.await()
            val acquired = CompletableDeferred<Unit>()
            val contender =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    AttachmentStorage.pathLock.withLock { acquired.complete(Unit) }
                }
            assertFalse(
                acquired.isCompleted,
                "the seed released the path lock before its DB row landed",
            )

            finishCreate.complete(Unit)
            seeded.await()
            contender.join()
            assertTrue(acquired.isCompleted, "the path lock is released after the row write")
        }
}
