@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.nav

import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUiState
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailCoordinator
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.SlotFakes
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskDetailDraftWriter
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.task
import com.singularity.todo.test.fakes.FakeTaskRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Two details that are on screen at the same time keep their drafts to themselves.
 *
 * ## What is at stake
 *
 * The flush is asked for by the entry that owns the draft: the entry's disposal calls
 * its own coordinator's `flushDraft()`. Nothing global knows about any draft, so a
 * detail that leaves can only ever write *its own* row.
 *
 * That is the property two simultaneously composed details have to keep — the case
 * where the app holds more than one detail at a time, in different navigation stacks.
 * If the ownership were wrong — if the disposal of one entry could reach another
 * entry's coordinator, or the write were addressed to the wrong row — the disposal of
 * one detail would store the *other* detail's pending draft.
 *
 * The test therefore keeps two details alive at once, each with its own pending
 * edit, and lets one of them leave.
 */
@Tag("fast")
class DraftsOfTwoEntriesStayApartTest {
    @Test
    fun `the disposal of one detail writes its own draft and no other`() =
        runTest {
            val fakes = SlotFakes(taskRepository = { RecordingRowsRepository(it) })
            val repo = fakes.taskRepo as RecordingRowsRepository
            repo.seed(task("t1", title = "First"))
            repo.seed(task("t2", title = "Second"))

            // One writer, as in production: it is the application-wide singleton. What
            // keeps the two details apart is the row each write is addressed to, not
            // the writer.
            val writer = TaskDetailDraftWriter(backgroundScope)

            // Two entries, each with its own screen and its own scope — two stacks
            // that happen to hold a detail at the same time.
            val first = detail(fakes, writer, TaskId("t1"))
            val second = detail(fakes, writer, TaskId("t2"))
            runCurrent()

            // Both details are typed into at the same time.
            first.onIntent(TaskDetailIntent.Domain.TitleChanged("First edited"))
            second.onIntent(TaskDetailIntent.Domain.TitleChanged("Second edited"))
            runCurrent()

            // The first detail leaves the composition: its disposal asks for its draft.
            first.flushDraft()
            pumpTheWrites()

            assertEquals(
                listOf("t1" to "First edited"),
                repo.written,
                "the disposal must write the row of its own detail, and only that row",
            )
            assertEquals(
                "Second",
                repo.tasks.value["t2"]?.title,
                "the other detail's draft must not be written by this disposal",
            )
            assertEquals(
                "Second edited",
                titleDraftOf(second),
                "the other detail's pending edit must survive the other detail's disposal",
            )

            // The second detail leaves later, and writes its own draft then.
            second.flushDraft()
            pumpTheWrites()

            assertEquals(
                listOf("t1" to "First edited", "t2" to "Second edited"),
                repo.written,
                "each detail's disposal must write that detail's own draft",
            )
            assertEquals(
                "Second edited",
                repo.tasks.value["t2"]?.title,
                "the second detail's draft has to land when its own disposal asks for it",
            )
        }

    /**
     * A detail of its own task, with its own scope.
     *
     * The scope is its own job, so closing one detail's scope cannot cancel the
     * other's work — the two entries are independent, as two stacks are.
     */
    private fun TestScope.detail(
        fakes: SlotFakes,
        writer: TaskDetailDraftWriter,
        taskId: TaskId,
    ): TaskDetailCoordinator =
        TaskDetailCoordinator(
            deps = fakes.deps().copy(context = fakes.context().copy(debounceMs = NO_DEBOUNCE)),
            taskId = taskId,
            scope =
                testScope(
                    CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job])),
                ),
            writer = writer,
        )

    /** The title the detail currently shows in its draft. */
    private fun titleDraftOf(detail: TaskDetailCoordinator): String? =
        (detail.stateFlow.value as? TaskDetailUiState.Loaded)?.ui?.titleDraft?.value
}

/**
 * Lets the writes the writer's scope owns run.
 *
 * The writes live on the writer's scope, which in the test is the background scope —
 * so they are pumped by hand: advance a tick, then run what is due.
 */
private fun TestScope.pumpTheWrites() {
    advanceTimeBy(1)
    runCurrent()
}

/**
 * A debounce long enough that nothing is written before the test asks for it.
 *
 * The test is about what the *disposal* writes, so the debounced write must not
 * happen on its own.
 */
private const val NO_DEBOUNCE = 3_600_000L

/**
 * A repository that records which row every write addressed.
 *
 * The pairs are `(task id, title)` in the order the writes landed — which is what
 * says whose draft was written.
 */
private class RecordingRowsRepository(currentUser: ProfileAwareCurrentUser) :
    FakeTaskRepository(explicitCurrentUser = currentUser) {
    /** Every write that reached the repository, as `(task id, title)`. */
    val written = mutableListOf<Pair<String, String>>()

    override suspend fun update(item: Task): Result<Task> {
        written += item.id.value to item.title
        return super.update(item)
    }

    override suspend fun updateWith(
        id: TaskId,
        transform: (Task) -> Task,
    ): Result<Task> {
        val result = super.updateWith(id, transform)
        result.getOrNull()?.let { written += it.id.value to it.title }
        return result
    }
}
