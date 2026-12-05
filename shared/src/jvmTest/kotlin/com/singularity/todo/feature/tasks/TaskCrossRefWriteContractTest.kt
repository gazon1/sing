@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks

import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.textIndex
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.core.sync.SyncRepository
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.data.TaskRepositoryImpl
import com.singularity.todo.feature.tasks.domain.logic.DependencyValidatorImpl
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeTaskRepository
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The cross-reference contract of a generic row update: a row update edits a
 * row, and the cross-references of a row are not part of the row.
 *
 * ## Why this is a class of its own
 *
 * The scenarios live here rather than in [TaskRepositoryContractTest] because
 * that class is already at the size the detekt rule allows.
 *
 * ## What the contract is
 *
 * The tags of a task, the blocking edges and the follow-up edges live in
 * tables of their own. A generic update — [TaskRepository.update] and
 * [TaskRepository.updateWith] — writes the row and does not write them:
 *
 * - a read-modify-write whose transform changes them is refused: the
 *   transform saw the row *with* them, so a difference is a change the
 *   caller decided, and the write is not the operation that carries it;
 * - a whole-row write that claims them is refused, unless the claim is the
 *   truth;
 * - a whole-row write that says nothing about them makes no claim at all —
 *   a caller that read the row through a read that does not load them holds
 *   their emptiness, and that emptiness says nothing about the work. Such a
 *   write leaves the cross-references as they are;
 * - the operations that do write them — `setTags` and `setDependencies` —
 *   are the ones that may change them.
 *
 * A refused write leaves nothing behind: not the row, not the
 * cross-references, not the patch in the sync outbox.
 *
 * Both implementations run the scenarios: [FakeTaskCrossRefWriteContractTest]
 * and [RoomTaskCrossRefWriteContractTest]. The same assertions on both
 * sides are the parity the finding asked for: a fake that answered a
 * different question would pass its own tests and fail the production ones.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("slow")
@Tag("slow:data")
abstract class TaskCrossRefWriteContractTest {
    private val alice = UserId("alice")
    private val tagA = TagId.fromString("tag-xr-a")
    private val tagB = TagId.fromString("tag-xr-b")

    /** Creates a repository scoped to [userId]. Called once per test by the base class. */
    protected abstract suspend fun newRepository(userId: UserId): TaskRepository

    /**
     * How many patches the sync outbox holds.
     *
     * The fake task repository has no outbox of its own — it never enqueues
     * anything — so it answers zero, and the check that the outbox did not
     * move is a check the production side carries.
     */
    protected abstract suspend fun syncOutboxSize(): Int

    /** A row of the profile, with a chosen title and a chosen set of tags. */
    private fun task(
        id: String,
        title: String = "Pay the rent",
        tags: List<TagId> = emptyList(),
    ): Task =
        Task(
            id = TaskId(id),
            title = title,
            tags = tags,
            userId = alice,
            createdAt = Instant.fromEpochMilliseconds(1_000),
            updatedAt = Instant.fromEpochMilliseconds(1_000),
        )

    /** The tags the database holds for a row. */
    private suspend fun TaskRepository.tagsOf(id: String): Set<TagId> = getTagIds(TaskId(id)).first().toSet()

    /** The open prerequisites of a row. */
    private suspend fun TaskRepository.prerequisitesOf(id: String): Set<String> =
        openBlockersOf(TaskId(id)).map { it.id.value }.toSet()

    /**
     * A whole-row write that claims other tags is refused.
     *
     * The claim is a change the caller decided, and the write does not carry
     * it: the row would be written with the old tags while the caller
     * believes the work was retagged.
     */
    @Test
    fun `a whole-row write that claims other tags is refused`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("xr1", tags = listOf(tagA))).getOrThrow()
            advanceUntilIdle()
            val outboxBefore = syncOutboxSize()

            val result = repo.update(task("xr1", title = "Retagged", tags = listOf(tagB)))

            assertTrue(result.isFailure, "a generic update may not change the tags of a row")
            assertTrue(
                result.exceptionOrNull()?.message?.contains("setTags") == true,
                "the refusal names the operation that changes the tags: ${result.exceptionOrNull()?.message}",
            )
            assertEquals("Pay the rent", repo.get(TaskId("xr1"))?.title, "the row was not written")
            assertEquals(setOf(tagA), repo.tagsOf("xr1"), "the tags of the row were not touched")
            assertEquals(outboxBefore, syncOutboxSize(), "a refused write enqueues no patch")
        }

    /**
     * A whole-row write that claims other dependencies is refused.
     *
     * The edges live in the same cross-reference table the tags live in, and
     * the same rule holds for them.
     */
    @Test
    fun `a whole-row write that claims other dependencies is refused`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("xr2")).getOrThrow()
            repo.create(task("xr2-prereq")).getOrThrow()
            repo.create(task("xr2-other")).getOrThrow()
            advanceUntilIdle()
            repo.setDependencies(TaskId("xr2"), setOf(TaskId("xr2-prereq"))).getOrThrow()
            val outboxBefore = syncOutboxSize()

            val result =
                repo.update(
                    task("xr2", title = "Rewired").copy(blockedBy = setOf(TaskId("xr2-other"))),
                )

            assertTrue(result.isFailure, "a generic update may not change the edges of a row")
            assertTrue(
                result.exceptionOrNull()?.message?.contains("setDependencies") == true,
                "the refusal names the operation that changes the edges: ${result.exceptionOrNull()?.message}",
            )
            assertEquals("Pay the rent", repo.get(TaskId("xr2"))?.title, "the row was not written")
            assertEquals(
                setOf("xr2-prereq"),
                repo.prerequisitesOf("xr2"),
                "the edges of the row were not touched",
            )
            assertEquals(outboxBefore, syncOutboxSize(), "a refused write enqueues no patch")
        }

    /**
     * A read-modify-write whose transform changes the tags is refused.
     *
     * The transform saw the row with its tags, so a change of them is a
     * decision the caller made — and the decision belongs to `setTags`.
     */
    @Test
    fun `a read-modify-write that changes the tags is refused`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("xr3", tags = listOf(tagA))).getOrThrow()
            advanceUntilIdle()
            val outboxBefore = syncOutboxSize()

            val result =
                repo.updateWith(TaskId("xr3")) { current ->
                    current.copy(title = "Retagged in place", tags = listOf(tagB))
                }

            assertTrue(result.isFailure, "a generic update may not change the tags of a row")
            assertEquals("Pay the rent", repo.get(TaskId("xr3"))?.title, "the edit did not land")
            assertEquals(setOf(tagA), repo.tagsOf("xr3"), "the tags of the row were not touched")
            assertEquals(outboxBefore, syncOutboxSize(), "a refused write enqueues no patch")
        }

    /**
     * A read-modify-write whose transform changes the edges is refused.
     *
     * The same rule as for the tags: the edges are cross-references, and
     * `setDependencies` is the operation that writes them.
     */
    @Test
    fun `a read-modify-write that changes the dependencies is refused`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("xr4")).getOrThrow()
            repo.create(task("xr4-prereq")).getOrThrow()
            repo.create(task("xr4-other")).getOrThrow()
            advanceUntilIdle()
            repo.setDependencies(TaskId("xr4"), setOf(TaskId("xr4-prereq"))).getOrThrow()
            val outboxBefore = syncOutboxSize()

            val result =
                repo.updateWith(TaskId("xr4")) { current ->
                    current.copy(title = "Rewired in place", blockedBy = setOf(TaskId("xr4-other")))
                }

            assertTrue(result.isFailure, "a generic update may not change the edges of a row")
            assertEquals("Pay the rent", repo.get(TaskId("xr4"))?.title, "the edit did not land")
            assertEquals(
                setOf("xr4-prereq"),
                repo.prerequisitesOf("xr4"),
                "the edges of the row were not touched",
            )
            assertEquals(outboxBefore, syncOutboxSize(), "a refused write enqueues no patch")
        }

    /**
     * A whole-row write that says nothing about the cross-references makes no
     * claim about them.
     *
     * A caller that read the row through a read that does not load the
     * cross-references holds their emptiness, and that emptiness says nothing
     * about the work. The write leaves them as they are — it neither claims
     * them nor removes them.
     */
    @Test
    fun `a whole-row write that carries no cross-references leaves them as they are`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("xr5", tags = listOf(tagA))).getOrThrow()
            repo.create(task("xr5-prereq")).getOrThrow()
            advanceUntilIdle()
            repo.setDependencies(TaskId("xr5"), setOf(TaskId("xr5-prereq"))).getOrThrow()

            val result = repo.update(task("xr5", title = "Edited without a claim"))

            assertTrue(result.isSuccess, "a row that says nothing about them makes no claim: $result")
            assertEquals("Edited without a claim", repo.get(TaskId("xr5"))?.title, "the row was written")
            assertEquals(setOf(tagA), repo.tagsOf("xr5"), "the tags of the row are left alone")
            assertEquals(
                setOf("xr5-prereq"),
                repo.prerequisitesOf("xr5"),
                "the edges of the row are left alone",
            )
        }

    /**
     * A read-modify-write that keeps the cross-references writes the row.
     *
     * The refusal is about a change of them, not about their presence: an
     * ordinary edit of a tagged task is an ordinary edit.
     */
    @Test
    fun `a read-modify-write that keeps the cross-references writes the row`() =
        runTest {
            val repo = newRepository(alice)
            repo.create(task("xr6", tags = listOf(tagA))).getOrThrow()
            repo.create(task("xr6-prereq")).getOrThrow()
            advanceUntilIdle()
            repo.setDependencies(TaskId("xr6"), setOf(TaskId("xr6-prereq"))).getOrThrow()

            val result =
                repo.updateWith(TaskId("xr6")) { current ->
                    current.copy(title = "Edited in place")
                }

            assertTrue(result.isSuccess, "an ordinary edit is an ordinary edit: $result")
            assertEquals("Edited in place", repo.get(TaskId("xr6"))?.title, "the row was written")
            assertEquals(setOf(tagA), repo.tagsOf("xr6"), "the tags of the row are left alone")
            assertEquals(
                setOf("xr6-prereq"),
                repo.prerequisitesOf("xr6"),
                "the edges of the row are left alone",
            )
        }
}

/**
 * Runs the cross-reference contract against [FakeTaskRepository].
 *
 * Fast (~100 ms): no SQLite, no I/O.
 */
@Epic("Tasks")
@Feature("Tasks")
class FakeTaskCrossRefWriteContractTest : TaskCrossRefWriteContractTest() {
    override suspend fun newRepository(userId: UserId): TaskRepository {
        val auth = FakeAuthRepository(Session.Anonymous(userId))
        val currentUser = FakeProfileAwareCurrentUser(auth)
        return FakeTaskRepository(explicitCurrentUser = currentUser)
    }

    /** The fake task repository has no outbox of its own: it enqueues nothing. */
    override suspend fun syncOutboxSize(): Int = 0
}

/**
 * Runs the cross-reference contract against a real [TaskRepositoryImpl] backed
 * by a BundledSQLiteDriver on a throwaway in-memory database.
 */
@Tag("slow")
class RoomTaskCrossRefWriteContractTest : TaskCrossRefWriteContractTest() {
    // One database per test class, shared across all test methods - the same shape
    // as the sibling Room contract tests.
    private val fixtureLazy = lazy { DatabaseTestFixture.inMemory() }
    private val fixture: DatabaseTestFixture by fixtureLazy

    private val dbLazy =
        lazy {
            fixture.database()
        }
    private val db: AppDatabase by dbLazy

    /** The outbox the production repository enqueues its patches into. */
    private var syncRepository: FakeSyncRepository? = null

    @AfterTest
    fun tearDown() {
        if (fixtureLazy.isInitialized()) fixture.close()
    }

    override suspend fun newRepository(userId: UserId): TaskRepository {
        val auth = FakeAuthRepository(Session.Anonymous(userId))
        val currentUser = FakeProfileAwareCurrentUser(auth)
        val syncRepo: SyncRepository = FakeSyncRepository()
        syncRepository = syncRepo as FakeSyncRepository
        return TaskRepositoryImpl(
            taskDao = db.taskDao(),
            textIndex = db.textIndex(currentUser),
            clock = kotlin.time.Clock.System,
            currentUser = currentUser,
            syncRepository = syncRepo,
            dependencyValidator = DependencyValidatorImpl(db.taskDao(), currentUser),
            unitOfWork = RoomUnitOfWork(db),
        )
    }

    override suspend fun syncOutboxSize(): Int = syncRepository?.enqueuedEntities?.size ?: 0
}
