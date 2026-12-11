@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Covers the draft slot: seeding, immediate echo of a keystroke, and debounced persistence.
 *
 * The debounce cases replace the two real-time `delay()` calls the previous god-VM test
 * needed, and assert on the repository rather than on a captured flag. The 300ms debounce
 * is crossed with `advanceTimeBy`, so no wall-clock time passes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
@Epic("Tasks")
@Feature("Presentation")
class TaskDraftSlotTest {
    @Test
    fun `draft is empty before seeding`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1"))
            val slot =
                TaskDraftSlot(
                    core = fakes.core(),
                    context = fakes.context(),
                    scope = testSlotScope(backgroundScope),
                    writer = TaskDetailDraftWriter(backgroundScope),
                    taskFlow = source.state,
                    onError = {},
                    onSaved = {},
                )

            assertEquals("", slot.state.value.title.value)
        }

    @Test
    fun `seed initialises title and description`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1", title = "Original"))
            val slot =
                TaskDraftSlot(
                    core = fakes.core(),
                    context = fakes.context(),
                    scope = testSlotScope(backgroundScope),
                    writer = TaskDetailDraftWriter(backgroundScope),
                    taskFlow = source.state,
                    onError = {},
                    onSaved = {},
                )

            slot.seed("Original", "Body")

            assertEquals("Original", slot.state.value.title.value)
            assertEquals("Body", slot.state.value.description.value)
        }

    @Test
    fun `seed is idempotent so a second call cannot clobber an in-progress edit`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1", title = "Original"))
            val slot =
                TaskDraftSlot(
                    core = fakes.core(),
                    context = fakes.context(),
                    scope = testSlotScope(backgroundScope),
                    writer = TaskDetailDraftWriter(backgroundScope),
                    taskFlow = source.state,
                    onError = {},
                    onSaved = {},
                )

            slot.seed("Original", "Body")
            slot.onIntent(TaskDetailIntent.Domain.TitleChanged("User edit"))
            // A remote task update arriving mid-edit must not reset the text field.
            slot.seed("Changed remotely", "Changed remotely")

            assertEquals("User edit", slot.state.value.title.value)
        }

    @Test
    fun `title change updates the draft immediately`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1"))
            val slot =
                TaskDraftSlot(
                    core = fakes.core(),
                    context = fakes.context(),
                    scope = testSlotScope(backgroundScope),
                    writer = TaskDetailDraftWriter(backgroundScope),
                    taskFlow = source.state,
                    onError = {},
                    onSaved = {},
                )
            slot.seed("Original", "")
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))

            assertEquals("Edited", slot.state.value.title.value)
        }

    @Test
    fun `title change persists after the debounce window`() =
        runTest {
            val fakes = SlotFakes()
            // The slot writes through to `update`, which production rejects for a row that
            // does not exist — so the task has to be seeded, as it would be in the app.
            fakes.taskRepo.seed(task("t1", title = "Original"))
            val source = TaskSource(task("t1", title = "Original"))
            val slot =
                TaskDraftSlot(
                    core = fakes.core(),
                    context = fakes.context(),
                    scope = testSlotScope(backgroundScope),
                    writer = TaskDetailDraftWriter(backgroundScope),
                    taskFlow = source.state,
                    onError = {},
                    onSaved = {},
                )
            slot.seed("Original", "")
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
            // Virtual time past the 300ms debounce configured in TaskDetailDeps.
            advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()

            assertEquals(
                "Edited",
                fakes.taskRepo.tasks.value["t1"]
                    ?.title,
            )
        }

    @Test
    fun `description change persists and blank is stored as null`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1").copy(description = "Old"))
            val slot =
                TaskDraftSlot(
                    core = fakes.core(),
                    context = fakes.context(),
                    scope = testSlotScope(backgroundScope),
                    writer = TaskDetailDraftWriter(backgroundScope),
                    taskFlow = source.state,
                    onError = {},
                    onSaved = {},
                )
            slot.seed("Original", "Old")
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.DescriptionChanged("  "))
            advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()

            assertEquals(
                null,
                fakes.taskRepo.tasks.value["t1"]
                    ?.description,
            )
        }

    @Test
    fun `debounced title write does not feed back into further writes`() =
        runTest {
            val fakes = SlotFakes()
            // The slot writes through to `update`, which production rejects for a row that
            // does not exist — so the task has to be seeded, as it would be in the app.
            fakes.taskRepo.seed(task("t1", title = "Original"))
            val source = TaskSource(task("t1", title = "Original"))
            val slot =
                TaskDraftSlot(
                    core = fakes.core(),
                    context = fakes.context(),
                    scope = testSlotScope(backgroundScope),
                    writer = TaskDetailDraftWriter(backgroundScope),
                    taskFlow = source.state,
                    onError = {},
                    onSaved = {},
                )
            slot.seed("Original", "")
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited title"))
            advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()
            val afterFirstWrite =
                fakes.taskRepo.tasks.value["t1"]
                    ?.updatedAt
            assertNotNull(afterFirstWrite, "the debounced write should have landed")

            // A write stamps a new updatedAt, which re-emits the repository observation. If
            // that fed back into the collector, the debounce loop would rewrite forever.
            advanceTimeBy(5_000)
            runCurrent()
            val afterQuietPeriod =
                fakes.taskRepo.tasks.value["t1"]
                    ?.updatedAt
            assertEquals(afterFirstWrite, afterQuietPeriod, "the debounce must not loop on its own write")
            assertEquals(
                "Edited title",
                fakes.taskRepo.tasks.value["t1"]
                    ?.title,
            )
        }

    @Test
    fun `the persisted title keeps fields the user did not touch`() =
        runTest {
            val fakes = SlotFakes()
            // The slot writes through to `update`, which production rejects for a row that
            // does not exist — so the task has to be seeded, as it would be in the app.
            fakes.taskRepo.seed(task("t1", title = "Original").copy(emoji = "🎯"))
            val source = TaskSource(task("t1", title = "Original").copy(emoji = "🎯"))
            val slot =
                TaskDraftSlot(
                    core = fakes.core(),
                    context = fakes.context(),
                    scope = testSlotScope(backgroundScope),
                    writer = TaskDetailDraftWriter(backgroundScope),
                    taskFlow = source.state,
                    onError = {},
                    onSaved = {},
                )
            slot.seed("Original", "")
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
            advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()

            val saved = fakes.taskRepo.tasks.value["t1"]
            assertNotNull(saved)
            assertEquals("🎯", saved.emoji, "an unrelated field must survive a debounced title write")
        }

    @Test
    fun `a blank title is refused and the draft returns to the stored one`() =
        runTest {
            val fakes = SlotFakes()
            fakes.taskRepo.seed(task("t1", title = "Original"))
            val source = TaskSource(task("t1", title = "Original"))
            val slot =
                TaskDraftSlot(
                    core = fakes.core(),
                    context = fakes.context(),
                    scope = testSlotScope(backgroundScope),
                    writer = TaskDetailDraftWriter(backgroundScope),
                    taskFlow = source.state,
                    onError = {},
                    onSaved = {},
                )
            slot.seed("Original", "")
            runCurrent()

            // Whitespace-only, not the empty string: the rule the field and the write
            // share says a title of spaces is a title with no name.
            slot.onIntent(TaskDetailIntent.Domain.TitleChanged("   "))
            advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()

            assertEquals(
                "Original",
                fakes.taskRepo.tasks.value["t1"]
                    ?.title,
                "a blank title must not reach the store",
            )
            assertEquals(
                "Original",
                slot.state.value.title.value,
                "the field settles back on the title the store holds",
            )
            assertEquals(
                "Original",
                slot.state.value.originalTitle,
                "a refused edit leaves the draft clean",
            )
        }

    /**
     * The person empties the title to type a new one.
     *
     * Every step of the way is a shorter title than the one the task had, and none of
     * them is a name the person chose. A write of one of them would leave the task
     * named after the last character standing — and the blank title that ends the run
     * is refused, so the task would keep that mangled name for good.
     */
    @Test
    fun `a title that is only the stored title with its end cut off is not written`() =
        runTest {
            val fakes = SlotFakes()
            fakes.taskRepo.seed(task("t1", title = "Original"))
            val source = TaskSource(task("t1", title = "Original"))
            val slot =
                TaskDraftSlot(
                    core = fakes.core(),
                    context = fakes.context(),
                    scope = testSlotScope(backgroundScope),
                    writer = TaskDetailDraftWriter(backgroundScope),
                    taskFlow = source.state,
                    onError = {},
                    onSaved = {},
                )
            slot.seed("Original", "")
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Orig"))
            advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()

            assertEquals(
                "Original",
                fakes.taskRepo.tasks.value["t1"]
                    ?.title,
                "a title the person is still cutting short must not reach the store",
            )
        }

    /**
     * The same erasing, all the way to the blank title.
     *
     * The blank title is refused, so the field goes back to the title the store holds —
     * and the store still holds it, because none of the steps in between was written.
     */
    @Test
    fun `emptying the title leaves the stored title alone`() =
        runTest {
            val fakes = SlotFakes()
            fakes.taskRepo.seed(task("t1", title = "Original"))
            val source = TaskSource(task("t1", title = "Original"))
            val slot =
                TaskDraftSlot(
                    core = fakes.core(),
                    context = fakes.context(),
                    scope = testSlotScope(backgroundScope),
                    writer = TaskDetailDraftWriter(backgroundScope),
                    taskFlow = source.state,
                    onError = {},
                    onSaved = {},
                )
            slot.seed("Original", "")
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.TitleChanged("O"))
            advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()
            slot.onIntent(TaskDetailIntent.Domain.TitleChanged(""))
            advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()

            assertEquals(
                "Original",
                fakes.taskRepo.tasks.value["t1"]
                    ?.title,
                "the task must not keep the name the person erased on the way to a new one",
            )
            assertEquals(
                "Original",
                slot.state.value.title.value,
                "the field settles back on the title the store holds",
            )
        }

    /**
     * A title the person meant to shorten is written when the screen is left.
     *
     * The debounced write holds the shortened title back; the flush is the last chance
     * the edit has, and it writes it.
     */
    @Test
    fun `a shortened title is written when the draft is flushed`() =
        runTest {
            val fakes = SlotFakes()
            fakes.taskRepo.seed(task("t1", title = "Original"))
            val source = TaskSource(task("t1", title = "Original"))
            val slot =
                TaskDraftSlot(
                    core = fakes.core(),
                    context = fakes.context(),
                    scope = testSlotScope(backgroundScope),
                    writer = TaskDetailDraftWriter(backgroundScope),
                    taskFlow = source.state,
                    onError = {},
                    onSaved = {},
                )
            slot.seed("Original", "")
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Orig"))
            advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()
            slot.flush().await()

            assertEquals(
                "Orig",
                fakes.taskRepo.tasks.value["t1"]
                    ?.title,
                "the flush is the last chance the shortened title has",
            )
        }
}

@Test
fun `a task-field change after a saved title edit does not replay the edit or pulse again`() =
    runTest {
        val fakes = SlotFakes()
        fakes.taskRepo.seed(task("t1", title = "Original"))
        val source = TaskSource(task("t1", title = "Original"))
        var saved = 0
        val slot =
            TaskDraftSlot(
                core = fakes.core(),
                context = fakes.context(),
                scope = testSlotScope(backgroundScope),
                writer = TaskDetailDraftWriter(backgroundScope),
                taskFlow = source.state,
                onError = {},
                onSaved = { saved++ },
            )
        slot.seed("Original", "")
        runCurrent()

        slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
        advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
        runCurrent()
        assertEquals(1, saved)
        assertEquals(
            "Edited",
            fakes.taskRepo.tasks.value["t1"]
                ?.title,
        )
        val afterFirstWrite =
            fakes.taskRepo.tasks.value["t1"]
                ?.updatedAt

        // An unrelated task change (e.g. priority) emits a new task row. The
        // previous debounced title edit must not be replayed against it: that
        // would rewrite the title and report a save the user did not make.
        source.emit(
            source.state.value!!.copy(priority = com.singularity.todo.feature.tasks.domain.model.TaskPriority.High),
        )
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(1, saved, "no extra save pulse for an unrelated task change")
        assertEquals(
            afterFirstWrite,
            fakes.taskRepo.tasks.value["t1"]
                ?.updatedAt,
            "no redundant rewrite",
        )
        assertEquals(
            "Edited",
            fakes.taskRepo.tasks.value["t1"]
                ?.title,
        )
    }

private const val DEBOUNCE_PLUS_SETTLE = 400L
