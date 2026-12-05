package com.singularity.todo.feature.tasks

import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.TaskDao
import com.singularity.todo.core.database.textIndex
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.domain.model.TagEditActor
import com.singularity.todo.feature.tasks.data.TaskRepositoryImpl
import com.singularity.todo.feature.tasks.domain.logic.DependencyValidatorImpl
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The tag set of a task, written as one unit of work, against a real database.
 *
 * ## What is under test
 *
 * A tag set is not a field of the row: it lives in the cross-reference table,
 * next to the bookkeeping of which tags the AI may not propose again. Writing it
 * therefore touches more than one place, and the places have to agree with each
 * other when the write is done:
 *
 * - a **replacement** states the whole set — what the caller says the task
 *   carries, whether or not it carried it before;
 * - a **delta** is computed from the set the database holds at the moment of the
 *   write, not from the set the caller last saw;
 * - a **removal** by the user is remembered: the AI may not bring that tag back
 *   on its own, until the user puts it back on purpose;
 * - an **undo** of a removal puts the tag back, and the memory of the removal
 *   stands;
 * - the tags of a **series** are shared: a member that changes its tags drags the
 *   rest of the series along.
 *
 * The fake repository has these rules too, but as code the test reads; here the
 * rules are the ones the database actually keeps.
 */
@Tag("slow")
@Tag("slow:data")
@Epic("Tasks")
@Feature("Tasks")
class TaskRepositoryTagWriteTest {
    private val alice = UserId("alice")
    private val tagA = TagId.fromString("tag-a")
    private val tagB = TagId.fromString("tag-b")
    private val seriesId = TaskSeriesId("series-1")

    private val fixture = DatabaseTestFixture.onDisk()
    private val db: AppDatabase by lazy { fixture.database() }

    @AfterTest
    fun tearDown() {
        fixture.close()
    }

    private fun repo(taskDao: TaskDao = db.taskDao()): TaskRepository {
        val auth = FakeAuthRepository(Session.Anonymous(alice))
        val currentUser = FakeProfileAwareCurrentUser(auth)
        return TaskRepositoryImpl(
            taskDao = taskDao,
            textIndex = db.textIndex(currentUser),
            clock = Clock.System,
            currentUser = currentUser,
            syncRepository = FakeSyncRepository(),
            dependencyValidator = DependencyValidatorImpl(db.taskDao(), currentUser),
            unitOfWork = RoomUnitOfWork(db),
        )
    }

    private fun task(
        id: String,
        tags: List<TagId> = emptyList(),
        seriesId: TaskSeriesId? = null,
    ) = Task(
        id = TaskId(id),
        title = "Pay the rent",
        tags = tags,
        userId = alice,
        seriesId = seriesId,
        createdAt = Clock.System.now(),
        updatedAt = Clock.System.now(),
    )

    private suspend fun TaskRepository.tagsOf(id: String): Set<TagId> = getTagIds(TaskId(id)).first().toSet()

    private suspend fun TaskRepository.suppressedOf(id: String): Set<TagId> = get(TaskId(id))!!.aiSuppressedTagIds

    @Test
    fun `a replacement states the whole set`() =
        runTest {
            val repo = repo()
            repo.create(task("t1", tags = listOf(tagA))).getOrThrow()

            repo.setTags(TaskId("t1"), listOf(tagB), TagEditActor.User).getOrThrow()

            assertEquals(
                setOf(tagB),
                repo.tagsOf("t1"),
                "the replacement says what the task carries — the tag it carried before is gone",
            )
        }

    @Test
    fun `a removal that removes nothing reports that nothing changed`() =
        runTest {
            val repo = repo()
            repo.create(task("t1", tags = listOf(tagA))).getOrThrow()

            val changed = repo.removeTags(TaskId("t1"), listOf(tagB), TagEditActor.User).getOrThrow()

            assertFalse(changed, "a removal of a tag the task does not carry changes nothing")
            assertEquals(setOf(tagA), repo.tagsOf("t1"), "the tags the task carried are still there")
        }

    @Test
    fun `a removal that removes something reports that something changed`() =
        runTest {
            val repo = repo()
            repo.create(task("t1", tags = listOf(tagA))).getOrThrow()

            val changed = repo.removeTags(TaskId("t1"), listOf(tagA), TagEditActor.User).getOrThrow()

            assertTrue(changed, "the caller that offers an undo has to know that there is one")
            assertEquals(emptySet(), repo.tagsOf("t1"), "the tag is off the task")
        }

    @Test
    fun `a tag the user removed does not come back through an AI proposal`() =
        runTest {
            val repo = repo()
            repo.create(task("t1", tags = listOf(tagA))).getOrThrow()

            repo.removeTags(TaskId("t1"), listOf(tagA), TagEditActor.User).getOrThrow()
            repo.addTags(TaskId("t1"), listOf(tagA), TagEditActor.AiProposal).getOrThrow()

            assertEquals(
                emptySet(),
                repo.tagsOf("t1"),
                "the AI does not put back a tag the user removed on purpose",
            )
            assertEquals(
                setOf(tagA),
                repo.suppressedOf("t1"),
                "the removal is remembered: the AI may not propose this tag again",
            )
        }

    @Test
    fun `the user putting the tag back clears the memory of the removal`() =
        runTest {
            val repo = repo()
            repo.create(task("t1", tags = listOf(tagA))).getOrThrow()

            repo.removeTags(TaskId("t1"), listOf(tagA), TagEditActor.User).getOrThrow()
            repo.addTags(TaskId("t1"), listOf(tagA), TagEditActor.User).getOrThrow()

            assertEquals(setOf(tagA), repo.tagsOf("t1"), "the tag is back on the task")
            assertEquals(
                emptySet(),
                repo.suppressedOf("t1"),
                "a new decision to have the tag clears the old decision not to have it",
            )
        }

    @Test
    fun `the undo of a removal puts the tag back and the memory of the removal stands`() =
        runTest {
            val repo = repo()
            repo.create(task("t1", tags = listOf(tagA))).getOrThrow()

            repo.removeTags(TaskId("t1"), listOf(tagA), TagEditActor.User).getOrThrow()
            repo.addTags(TaskId("t1"), listOf(tagA), TagEditActor.UserUndo).getOrThrow()

            assertEquals(setOf(tagA), repo.tagsOf("t1"), "the undo puts the tag back")
            assertEquals(
                setOf(tagA),
                repo.suppressedOf("t1"),
                "the undo is not a new decision to have the tag: the AI stays quiet about it",
            )
        }

    @Test
    fun `a tag change on one member of a series reaches the other members`() =
        runTest {
            val repo = repo()
            repo
                .createSeries(
                    listOf(
                        task("s1", seriesId = seriesId),
                        task("s2", seriesId = seriesId),
                    ),
                ).getOrThrow()

            repo.addTags(TaskId("s1"), listOf(tagA), TagEditActor.User).getOrThrow()

            assertEquals(
                setOf(tagA),
                repo.tagsOf("s1"),
                "the member that was edited carries the tag",
            )
            assertEquals(
                setOf(tagA),
                repo.tagsOf("s2"),
                "the tags of a series are shared: the other member follows",
            )
        }
}
