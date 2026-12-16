@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.proposals.domain.usecase

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.projects.domain.usecase.DeleteProjectUseCase
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.domain.model.TagEditActor
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeChecklistRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeTagsRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.FakeTimeTrackingRepository
import com.singularity.todo.test.fakes.TestUsers
import com.singularity.todo.test.fakes.testReminderCleanup
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Covers the ordering of [ProposalDispatch]'s tag plans.
 *
 * [ProposalPlan.AddTags] and [ProposalPlan.RemoveTags] are deltas: they read the
 * task's tags and write the result back. The repository reads the set inside the
 * write, so two plans at once — a confirm racing the bulk confirm — cannot both
 * write the set they read before either wrote: the second one reads what the first
 * one wrote.
 *
 * These tests hold one write open to prove the second waits. They fail if the
 * dispatch goes back to reading the tags itself, and they use no sleeps: the order
 * is set by a [CompletableDeferred] gate.

 * ## What this test is, and is not
 *
 * This is a **caller-level** test: it shows that the caller hands over a *delta* and
 * never reads the set itself to decide what to write, and that the write it asks for
 * does not overlap another write. It runs against [FakeTaskRepository], so what it
 * proves about the ordering is a property of the fake. The production property — the
 * read is inside the transaction that writes it — is proved against a real database in
 * `TaskRepositoryAtomicWriteTest` and `TaskRepositoryTagWriteTest`.
 */
@Tag("fast")
@Epic("Proposals")
@Feature("Dispatch")
class ProposalDispatchTagRaceTest {
    private val clock = FakeClock()
    private val user: UserId = TestUsers.DEFAULT
    private val now: Instant = Instant.parse("2026-01-15T12:00:00Z")
    private val taskId = TaskId("t1")
    private val tagA = TagId.fromString("tag-a")
    private val tagB = TagId.fromString("tag-b")
    private val tagC = TagId.fromString("tag-c")

    private fun seedTask(): FakeTaskRepository =
        FakeTaskRepository().apply {
            seed(
                Task(
                    id = taskId,
                    title = "A task",
                    userId = user,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }

    private fun dispatch(tasks: FakeTaskRepository): ProposalDispatch {
        val projects = FakeProjectsRepository(FakeProfileAwareCurrentUser(user))
        return ProposalDispatch(
            tasks = tasks,
            tags = FakeTagsRepository(),
            checklist = FakeChecklistRepository(),
            timeTracking = FakeTimeTrackingRepository(clock),
            notes = FakeNotesRepository(),
            projects = projects,
            deleteProject = DeleteProjectUseCase(projects, tasks),
            clock = clock,
            reminderCleanup = testReminderCleanup(),
        )
    }

    /**
     * A repository that holds the first tag write open inside the write.
     *
     * The gate is the fake's write hook, which runs inside the critical section the
     * production transaction is: a second writer waits for it exactly as it waits for
     * the database's one write connection.
     */
    private class GatedTagRepository : FakeTaskRepository() {
        val writeStarted = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()

        /** Tag writes that have been asked for. */
        var startedWrites = 0
            private set

        /** Tag writes that have landed. */
        var landedWrites = 0
            private set

        private var gated = true

        init {
            writeHook = {
                if (gated) {
                    gated = false
                    writeStarted.complete(Unit)
                    releaseWrite.await()
                }
            }
        }

        override suspend fun setTags(
            taskId: TaskId,
            tagIds: List<TagId>,
            actor: TagEditActor,
        ): Result<Unit> {
            startedWrites++
            val result = super.setTags(taskId, tagIds, actor)
            landedWrites++
            return result
        }

        override suspend fun addTags(
            taskId: TaskId,
            tagIds: Collection<TagId>,
            actor: TagEditActor,
        ): Result<Unit> {
            startedWrites++
            val result = super.addTags(taskId, tagIds, actor)
            landedWrites++
            return result
        }

        override suspend fun removeTags(
            taskId: TaskId,
            tagIds: Collection<TagId>,
            actor: TagEditActor,
        ): Result<Boolean> {
            startedWrites++
            val result = super.removeTags(taskId, tagIds, actor)
            landedWrites++
            return result
        }
    }

    @Test
    fun `a second tag plan waits for the first, so neither change is lost`() =
        runTest {
            val tasks = GatedTagRepository()
            tasks.seed(
                Task(
                    id = taskId,
                    title = "A task",
                    userId = user,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            val dispatch = dispatch(tasks)

            val addingA = launch { dispatch.dispatch(ProposalPlan.AddTags(taskId, setOf(tagA)), user) }
            // The first plan has read the tags and is held inside its write.
            tasks.writeStarted.await()

            // The second plan starts while the first is in flight.
            val addingB = launch { dispatch.dispatch(ProposalPlan.AddTags(taskId, setOf(tagB)), user) }
            runCurrent()

            assertEquals(
                2,
                tasks.startedWrites,
                "the second plan must reach the repository",
            )
            assertEquals(
                0,
                tasks.landedWrites,
                "the second plan must wait for the first, not read the set it is about to replace",
            )

            tasks.releaseWrite.complete(Unit)
            runCurrent()
            addingA.join()
            addingB.join()

            assertEquals(
                setOf(tagA, tagB),
                tasks.tasks.value["t1"]
                    ?.tags
                    ?.toSet(),
                "both plans' tags are on the task: the later write read what the earlier one wrote",
            )
        }

    @Test
    fun `an add that starts during a remove keeps both decisions`() =
        runTest {
            val tasks = GatedTagRepository()
            tasks.seed(
                Task(
                    id = taskId,
                    title = "A task",
                    tags = listOf(tagA),
                    userId = user,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            val dispatch = dispatch(tasks)

            val removingA = launch { dispatch.dispatch(ProposalPlan.RemoveTags(taskId, setOf(tagA)), user) }
            tasks.writeStarted.await()

            val addingB = launch { dispatch.dispatch(ProposalPlan.AddTags(taskId, setOf(tagB)), user) }
            runCurrent()

            assertEquals(2, tasks.startedWrites, "the add must reach the repository")
            assertEquals(0, tasks.landedWrites, "the add must wait for the remove")

            tasks.releaseWrite.complete(Unit)
            runCurrent()
            removingA.join()
            addingB.join()

            assertEquals(
                setOf(tagB),
                tasks.tasks.value["t1"]
                    ?.tags
                    ?.toSet(),
                "the removal stands, and the tag added afterwards is there",
            )
        }

    /**
     * The rollback contract is untouched by the boundary.
     *
     * A tag write has nothing to take back — it sets a whole set, so a retry sets the
     * same one — and the dispatch reports the failure rather than swallowing it. The
     * failure has to leave the write free, or every later plan on this instance would
     * wait forever.
     */
    @Test
    fun `a refused tag plan reports the failure and does not hold the write`() =
        runTest {
            val tasks = FakeTaskRepository()
            tasks.seed(
                Task(
                    id = taskId,
                    title = "A task",
                    tags = listOf(tagA),
                    userId = user,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            tasks.addTagsOverride = Result.failure(IllegalStateException("refused"))
            val dispatch = dispatch(tasks)

            val failure =
                assertFailsWith<IllegalStateException> {
                    runCatchingCancellable {
                        dispatch.dispatch(ProposalPlan.AddTags(taskId, setOf(tagB)), user)
                    }.getOrThrow()
                }
            assertEquals("refused", failure.message, "the dispatch reports the real cause")

            assertEquals(
                listOf(tagA),
                tasks.tasks.value["t1"]?.tags,
                "the refused write changed nothing",
            )

            // The write is free: a later plan on the same instance still runs.
            tasks.addTagsOverride = null
            dispatch.dispatch(ProposalPlan.AddTags(taskId, setOf(tagB)), user)
            assertTrue(
                tasks.tasks.value["t1"]
                    ?.tags
                    ?.contains(tagB) == true,
                "a plan after a failure is not blocked by it",
            )
        }

    // ── A replacement and a delta share one boundary ────────────────────────────
    //
    // SetTaskTags states the whole set, which does not make it immune: a delta writes
    // the result of a read taken *before* the replacement, so it erases it. These hold
    // one side open to prove the two are ordered.

    @Test
    fun `a replacement that starts during an add is not erased by it`() =
        runTest {
            val tasks = GatedTagRepository()
            tasks.seed(task(tags = listOf(tagA)))
            val dispatch = dispatch(tasks)

            // AddTags reads {A} and is held inside its write.
            val addingB = launch { dispatch.dispatch(ProposalPlan.AddTags(taskId, setOf(tagB)), user) }
            tasks.writeStarted.await()

            // The replacement starts while the add is in flight.
            val replacing = launch { dispatch.dispatch(ProposalPlan.SetTaskTags(taskId, setOf(tagA)), user) }
            runCurrent()

            assertEquals(2, tasks.startedWrites, "the replacement must reach the repository")
            assertEquals(
                0,
                tasks.landedWrites,
                "the replacement must wait for the add, not be overwritten by its stale read",
            )

            tasks.releaseWrite.complete(Unit)
            runCurrent()
            addingB.join()
            replacing.join()

            assertEquals(
                setOf(tagA),
                tasks.tasks.value["t1"]
                    ?.tags
                    ?.toSet(),
                "the replacement is the later decision, and the add's stale write cannot undo it",
            )
        }

    @Test
    fun `an add that starts during a replacement is ordered after it`() =
        runTest {
            val tasks = GatedTagRepository()
            tasks.seed(task(tags = listOf(tagA)))
            val dispatch = dispatch(tasks)

            // The replacement drops A and is held open mid-write.
            val replacing = launch { dispatch.dispatch(ProposalPlan.SetTaskTags(taskId, setOf(tagB)), user) }
            tasks.writeStarted.await()

            // The add names a tag the *pre-replacement* set did not carry, so a stale read
            // shows up as A coming back.
            val addingC = launch { dispatch.dispatch(ProposalPlan.AddTags(taskId, setOf(tagC)), user) }
            runCurrent()

            assertEquals(2, tasks.startedWrites, "the add must reach the repository")
            assertEquals(0, tasks.landedWrites, "the add must wait for the replacement to land")

            tasks.releaseWrite.complete(Unit)
            runCurrent()
            replacing.join()
            addingC.join()

            assertEquals(
                setOf(tagB, tagC),
                tasks.tasks.value["t1"]
                    ?.tags
                    ?.toSet(),
                "the add reads the set the replacement wrote, so A does not come back",
            )
        }

    @Test
    fun `a replacement that starts during a remove is not erased by it`() =
        runTest {
            val tasks = GatedTagRepository()
            tasks.seed(task(tags = listOf(tagA)))
            val dispatch = dispatch(tasks)

            // RemoveTags reads {A} and is held inside its write.
            val removingA = launch { dispatch.dispatch(ProposalPlan.RemoveTags(taskId, setOf(tagA)), user) }
            tasks.writeStarted.await()

            val replacing = launch { dispatch.dispatch(ProposalPlan.SetTaskTags(taskId, setOf(tagB)), user) }
            runCurrent()

            assertEquals(2, tasks.startedWrites, "the replacement must reach the repository")
            assertEquals(0, tasks.landedWrites, "the replacement must wait for the remove")

            tasks.releaseWrite.complete(Unit)
            runCurrent()
            removingA.join()
            replacing.join()

            assertEquals(
                setOf(tagB),
                tasks.tasks.value["t1"]
                    ?.tags
                    ?.toSet(),
                "the replacement stands against the remove's stale write",
            )
        }

    @Test
    fun `a remove that starts during a replacement is ordered after it`() =
        runTest {
            val tasks = GatedTagRepository()
            tasks.seed(task(tags = listOf(tagA)))
            val dispatch = dispatch(tasks)

            // The replacement is held open mid-write.
            val replacing = launch { dispatch.dispatch(ProposalPlan.SetTaskTags(taskId, setOf(tagA, tagB)), user) }
            tasks.writeStarted.await()

            val removingA = launch { dispatch.dispatch(ProposalPlan.RemoveTags(taskId, setOf(tagA)), user) }
            runCurrent()

            assertEquals(2, tasks.startedWrites, "the remove must reach the repository")
            assertEquals(0, tasks.landedWrites, "the remove must wait for the replacement")

            tasks.releaseWrite.complete(Unit)
            runCurrent()
            replacing.join()
            removingA.join()

            assertEquals(
                setOf(tagB),
                tasks.tasks.value["t1"]
                    ?.tags
                    ?.toSet(),
                "the remove reads what the replacement wrote, so only A goes",
            )
        }

    /** A seeded task for these tests, with the given starting tags. */
    private fun task(tags: List<TagId>) =
        Task(
            id = taskId,
            title = "A task",
            tags = tags,
            userId = user,
            createdAt = now,
            updatedAt = now,
        )
}
