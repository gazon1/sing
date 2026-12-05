@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.domain.model.TagEditActor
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
import kotlin.test.assertTrue

/**
 * Covers the ordering of the entity slot's three tag paths.
 *
 * [TaskDetailIntent.Domain.RemoveTag], [TaskDetailIntent.Domain.RestoreTag] and
 * [TaskDetailIntent.Domain.SetTags] all change the task's tag set, and all of them
 * go through the repository, which reads the set inside the write that changes it.
 *
 * These tests hold the first write open to prove the second one waits for it rather
 * than reading the set it is about to replace. They fail if the slot goes back to
 * reading the tags itself and writing the whole list back.

 * ## What this test is, and is not
 *
 * This is a **caller-level** test: it shows that the caller hands over a *delta* and
 * never reads the set itself to decide what to write, and that the write it asks for
 * does not overlap another write. It runs against [FakeTaskRepository], so what it
 * proves about the ordering is a property of the fake. The production property — the
 * read is inside the transaction that writes it — is proved against a real database in
 * `TaskRepositoryAtomicWriteTest` and `TaskRepositoryTagWriteTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
@Epic("Tasks")
@Feature("Presentation")
class TaskEntitySlotTagRaceTest {
    private val tagA = TagId.fromString("tag-a")
    private val tagB = TagId.fromString("tag-b")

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
    fun `an undo that starts during a removal waits, and the tag comes back`() =
        runTest {
            val fakes = SlotFakes()
            val taskRepo = GatedTagRepository()
            taskRepo.seed(task("t1").copy(tags = listOf(tagA)))
            fakes.tagsRepo.seed(tag(tagA, "A"))
            val source = TaskSource(task("t1").copy(tags = listOf(tagA)))
            val slot =
                TaskEntitySlot(
                    taskId = TaskId("t1"),
                    core = fakes.core().copy(taskRepo = taskRepo),
                    children = fakes.children(),
                    scope = testSlotScope(backgroundScope),
                    taskFlow = source.state,
                    onError = {},
                )
            runCurrent()

            // The removal is held open mid-write: the tag is still on the task in storage.
            slot.onIntent(TaskDetailIntent.Domain.RemoveTag(tagA))
            taskRepo.writeStarted.await()

            // The undo starts while the removal is in flight.
            slot.onIntent(TaskDetailIntent.Domain.RestoreTag(tagA))
            runCurrent()

            assertEquals(
                2,
                taskRepo.startedWrites,
                "the undo must reach the repository, not be dropped",
            )
            assertEquals(
                0,
                taskRepo.landedWrites,
                "the undo must wait for the removal, not read the tags it is replacing",
            )

            taskRepo.releaseWrite.complete(Unit)
            runCurrent()

            assertEquals(
                listOf(tagA),
                taskRepo.tasks.value["t1"]?.tags,
                "the undo is the last write, so the tag the user put back is there",
            )
        }

    @Test
    fun `removing a tag and undoing it leaves exactly that tag`() =
        runTest {
            val fakes = SlotFakes()
            fakes.taskRepo.seed(task("t1").copy(tags = listOf(tagA)))
            fakes.tagsRepo.seed(tag(tagA, "A"))
            val source = TaskSource(task("t1").copy(tags = listOf(tagA)))
            val slot =
                TaskEntitySlot(
                    taskId = TaskId("t1"),
                    core = fakes.core(),
                    children = fakes.children(),
                    scope = testSlotScope(backgroundScope),
                    taskFlow = source.state,
                    onError = {},
                )
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.RemoveTag(tagA))
            runCurrent()
            assertTrue(
                fakes.taskRepo.tasks.value["t1"]
                    ?.tags
                    ?.isEmpty() == true,
                "the tag must be off the task",
            )

            slot.onIntent(TaskDetailIntent.Domain.RestoreTag(tagA))
            runCurrent()

            assertEquals(
                listOf(tagA),
                fakes.taskRepo.tasks.value["t1"]
                    ?.tags,
                "the undo puts the tag back exactly once",
            )
        }

    // ── A replacement and a delta share one boundary ────────────────────────────
    //
    // A replacement states the whole set, which does not make it immune: a delta
    // writes the result of a read taken *before* the replacement, so it erases it.
    // These two hold the delta open to prove the replacement is ordered against it
    // in both directions.

    @Test
    fun `a replacement that starts during a removal is not erased by it`() =
        runTest {
            val taskRepo = GatedTagRepository()
            val slot = slotFor(taskRepo, listOf(tagA), backgroundScope)
            runCurrent()

            // The removal reads {A} and is held inside its write.
            slot.onIntent(TaskDetailIntent.Domain.RemoveTag(tagA))
            taskRepo.writeStarted.await()

            // The replacement starts while the removal is in flight.
            slot.onIntent(TaskDetailIntent.Domain.SetTags(listOf(tagB)))
            runCurrent()

            assertEquals(
                2,
                taskRepo.startedWrites,
                "the replacement must reach the repository",
            )
            assertEquals(
                0,
                taskRepo.landedWrites,
                "the replacement must wait for the delta, not be overwritten by its stale read",
            )

            taskRepo.releaseWrite.complete(Unit)
            runCurrent()

            assertEquals(
                listOf(tagB),
                taskRepo.tasks.value["t1"]
                    ?.tags,
                "the replacement is the later decision, and the removal's stale write cannot undo it",
            )
        }

    @Test
    fun `a removal that starts during a replacement is ordered after it`() =
        runTest {
            val taskRepo = GatedTagRepository()
            val slot = slotFor(taskRepo, listOf(tagA), backgroundScope)
            runCurrent()

            // The replacement is held open mid-write.
            slot.onIntent(TaskDetailIntent.Domain.SetTags(listOf(tagA, tagB)))
            taskRepo.writeStarted.await()

            // The removal is issued while the replacement is in flight.
            slot.onIntent(TaskDetailIntent.Domain.RemoveTag(tagA))
            runCurrent()

            assertEquals(
                2,
                taskRepo.startedWrites,
                "the removal must reach the repository",
            )
            assertEquals(
                0,
                taskRepo.landedWrites,
                "the removal must wait for the replacement to land",
            )

            taskRepo.releaseWrite.complete(Unit)
            runCurrent()

            assertEquals(
                listOf(tagB),
                taskRepo.tasks.value["t1"]
                    ?.tags,
                "the removal reads the set the replacement wrote, so B survives it",
            )
        }

    @Test
    fun `an undo that starts during a replacement is ordered after it`() =
        runTest {
            val taskRepo = GatedTagRepository()
            val slot = slotFor(taskRepo, listOf(tagA), backgroundScope)
            runCurrent()

            // The replacement drops A and adds B, and is held open mid-write.
            slot.onIntent(TaskDetailIntent.Domain.SetTags(listOf(tagB)))
            taskRepo.writeStarted.await()

            slot.onIntent(TaskDetailIntent.Domain.RestoreTag(tagA))
            runCurrent()

            assertEquals(2, taskRepo.startedWrites, "the undo must reach the repository")
            assertEquals(0, taskRepo.landedWrites, "the undo must wait for the replacement")

            taskRepo.releaseWrite.complete(Unit)
            runCurrent()

            assertEquals(
                setOf(tagA, tagB),
                taskRepo.tasks.value["t1"]
                    ?.tags
                    ?.toSet(),
                "the undo adds the tag back onto the set the replacement wrote",
            )
        }

    /**
     * A slot over [taskRepo], whose screen shows [tags] on the task.
     *
     * The repository is seeded to agree with the screen, so the first write the test
     * triggers is the one the gate holds.
     */
    private fun slotFor(
        taskRepo: FakeTaskRepository,
        tags: List<TagId>,
        scope: CoroutineScope,
    ): TaskEntitySlot {
        val fakes = SlotFakes()
        val seeded = task("t1").copy(tags = tags)
        taskRepo.seed(seeded)
        fakes.tagsRepo.seed(tag(tagA, "A"), tag(tagB, "B"))
        return TaskEntitySlot(
            taskId = TaskId("t1"),
            core = fakes.core().copy(taskRepo = taskRepo),
            children = fakes.children(),
            scope = testSlotScope(scope),
            taskFlow = TaskSource(seeded).state,
            onError = {},
        )
    }
}
