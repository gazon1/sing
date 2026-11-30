@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.nav

import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.SlotFakes
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskDetailDraftWriter
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskDraftSlot
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskSource
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.task
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.testSlotScope
import com.singularity.todo.test.fakes.FakeTaskRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A flush of a recurring task has to keep *both* fields the person edited.
 *
 * ## The scenario
 *
 * A task that belongs to a series is one piece of work: its title and its
 * description are shared fields, so both of them are written to the whole
 * series. The draft slot's flush writes them as two independent writes, and
 * both of them are series writes — so the flush is the pair of racing callers.
 *
 * ## What went wrong
 *
 * A series write reads the members, changes each of them and writes the whole
 * list back. Two of those running at once both read the members as they were,
 * and whichever writes second silently reverts the other's change. The flush
 * reported success, and one of the two edits was gone — the person changed the
 * title and the description, navigated away, and found only one of the two on
 * the task.
 *
 * ## What the test makes certain
 *
 * [SlowSeriesRepository] makes the read take time, so the two writes of one
 * flush overlap for certain: without serialisation both of them read the
 * members as they were before either wrote. The series write therefore has to
 * serialise its read-modify-write, and the second writer has to read what the
 * first one wrote.
 */
@Tag("fast")
class FlushKeepsBothFieldsTest {
    @Test
    fun `a flush of a recurring task keeps the title and the description`() =
        runTest {
            val fakes = SlotFakes(taskRepository = { SlowSeriesRepository(it) })
            val repo = fakes.taskRepo as SlowSeriesRepository
            repo.seed(task("t1", title = "Original", seriesId = SERIES))
            val source = TaskSource(task("t1", title = "Original", seriesId = SERIES))
            val slot =
                TaskDraftSlot(
                    core = fakes.core(),
                    context = fakes.context(),
                    scope = testSlotScope(backgroundScope),
                    writer = TaskDetailDraftWriter(backgroundScope),
                    taskFlow = source.state,
                    onError = {},
                )
            // The debounce collectors subscribe before the edits reach them.
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
            slot.onIntent(TaskDetailIntent.Domain.DescriptionChanged("<p>Notes</p>"))

            // The pop: the flush writes both fields, before the debounce would.
            slot.flush()
            advanceTimeBy(FLUSH_WINDOW)
            runCurrent()

            val stored = repo.tasks.value["t1"]
            assertEquals(
                "Edited",
                stored?.title,
                "the title the person typed has to survive the flush that wrote it",
            )
            assertEquals(
                "Notes",
                stored?.description,
                "and so does the description — one write must not revert the other",
            )
        }
}

/** The series the recurring task belongs to. */
private val SERIES = TaskSeriesId("s1")

/**
 * How long the flush is given to land.
 *
 * Long enough for the two writes to finish — the second one starts after the
 * first one has written — and short enough that the debounce, which is 300ms,
 * has not fired yet: this test is about the flush.
 */
private const val FLUSH_WINDOW = 200L

/** How long a read of the series takes. */
private const val READ_LATENCY_MS = 50L

/**
 * A repository whose read of a series is slow enough for two writers to overlap.
 *
 * The snapshot is taken when the read starts and returned when the read ends,
 * so two overlapping reads see the same members — which is what makes the lost
 * update certain rather than likely.
 */
private class SlowSeriesRepository(currentUser: ProfileAwareCurrentUser) :
    FakeTaskRepository(explicitCurrentUser = currentUser) {
    override suspend fun getSeries(seriesId: TaskSeriesId): List<Task> {
        val snapshot = super.getSeries(seriesId)
        delay(READ_LATENCY_MS)
        return snapshot
    }
}
