@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.nav

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.SlotFakes
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskDetailDraftWriter
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskDraftSlot
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskSource
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.task
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.testSlotScope
import com.singularity.todo.test.fakes.FakeTaskRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The draft an entry leaves behind has to land — even though leaving destroys the
 * screen the draft belonged to (#3298).
 *
 * ## What is asserted
 *
 * The entry leaves the composition, and the entry's ViewModel goes with it, and its
 * scope goes with the ViewModel. A write that was still in flight when the entry was
 * destroyed therefore never finished, and the title the person typed was gone — the
 * pop that was supposed to keep it threw it away.
 *
 * So the write belongs to the writer, not to the screen: it is started on a scope the
 * entry's disposal does not cancel, and it lands whether or not the screen is still
 * there.
 *
 * ## Why the write is held open
 *
 * The gate in [GatedTaskRepository] is what makes this test about a *pending* write
 * rather than about a debounce that happened to land earlier. The write is in flight
 * — it has reached the repository and is waiting there — while the entry that asked
 * for it is destroyed. A write that belonged to that entry would be cancelled at
 * that moment; this one is not.
 *
 * ## Who asks for the write
 *
 * The entry does: its disposal asks for the flush. Nothing global knows about the
 * draft, so a pop of one entry can never write the draft of another.
 */
@Tag("fast")
class DraftSurvivesThePopTest {
    @Test
    fun `the disposal's write lands even when the screen that typed it is gone`() =
        runTest {
            val draft = pendingDraft()

            // The disposal: the flush runs, and the write it starts waits at the gate.
            draft.slot.flush()
            runCurrent()
            assertEquals(1, draft.repo.writes, "the flush has to start the write")

            // The entry is gone, and with it the screen that owned the draft.
            draft.screenScope.close()

            // The write is released, and it lands.
            draft.repo.release()
            pumpTheWrite()

            assertEquals(
                "Edited",
                draft.repo.tasks.value["t1"]
                    ?.title,
                "the draft has to survive the disposal that destroyed its screen",
            )
        }

    @Test
    fun `a delayed write does not overwrite the edit of the detail opened after it`() =
        runTest {
            val fakes = SlotFakes(taskRepository = { GatedTaskRepository(it) })
            val repo = fakes.taskRepo as GatedTaskRepository
            repo.seed(task("t1", title = "Original"))
            val writer = TaskDetailDraftWriter(backgroundScope)

            // Two details of the same task, one after the other: the first one is
            // typed and left, the second one is typed again. They share the writer,
            // and through it the queue that orders their writes.
            val first = detailSlot(fakes, repo, writer, title = "Edited")
            val second = detailSlot(fakes, repo, writer, title = "Edited again")
            runCurrent()

            // The first detail leaves: its write starts and waits at the gate.
            first.slot.flush()
            runCurrent()
            assertEquals(1, repo.writes, "the flush has to start the write")

            // The second detail is typed in the meantime; its write is asked for and
            // has to wait for the delayed one.
            second.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited again"))
            advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()
            assertEquals(1, repo.writes, "the newer edit waits for the delayed write")

            // The delayed write lands first, the newer one after it.
            repo.release()
            pumpTheWrite()

            assertEquals(
                "Edited again",
                repo.tasks.value["t1"]?.title,
                "the delayed write must not overwrite the newer edit",
            )
            assertEquals(2, repo.writes, "both writes have to land")
        }

    /**
     * The order is the order the writes were *asked for*, not the order they started in.
     *
     * The flush rides the writer's own scope, so it starts when the dispatcher gets
     * to it — which can be after the newer edit has already been written. A queue
     * that ordered by acquisition would let the older value land last, and the
     * newer edit would be gone.
     *
     * So the writer's scope here is a scheduler the test drives by hand: the flush
     * is asked for first and does not start until the test says so, while the newer
     * edit is asked for second and runs right away.
     */
    @Test
    fun `a flush that has not started yet still lands before the newer edit`() =
        runTest {
            val fakes = SlotFakes(taskRepository = { RecordingTaskRepository(it) })
            val repo = fakes.taskRepo as RecordingTaskRepository
            repo.seed(task("t1", title = "Original"))

            // The writer's scope is busy: the flush's coroutine waits there until the
            // test lets it run — the state a busy main thread produces in production.
            val writerScheduler = TestCoroutineScheduler()
            val writerScope = CoroutineScope(StandardTestDispatcher(writerScheduler) + Job())
            val writer = TaskDetailDraftWriter(writerScope)

            val first = detailSlot(fakes, repo, writer, title = "Edited")
            val second = detailSlot(fakes, repo, writer, title = "Edited again")
            runCurrent()

            // The first detail leaves: its write is asked for and waits on the scope.
            first.slot.flush()

            // The second detail is typed in the meantime; its write is asked for later.
            second.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited again"))
            advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()

            assertEquals(
                emptyList(),
                repo.titles,
                "the newer edit must wait for the flush that was asked for first",
            )

            // The flush's coroutine finally starts, and the newer edit follows it.
            writerScheduler.runCurrent()
            runCurrent()

            assertEquals(
                listOf("Edited", "Edited again"),
                repo.titles,
                "the writes must land in the order they were asked for",
            )
            assertEquals(
                "Edited again",
                repo.tasks.value["t1"]?.title,
                "the newer edit must be the one that is stored",
            )

            writerScope.cancel()
        }

    /**
     * The whole guarantee in one test: the delayed write, the entry's disposal, the
     * newer edit, and the latest value winning.
     *
     * The three pieces above are separate tests, and each of them is worth having — but
     * the property the issue asks for is their *interaction*: the old entry is gone, its
     * write is still in flight, the task is opened again and edited, and the value that
     * has to survive is the new one. A regression that broke only that combination — a
     * write that stopped belonging to the writer, a queue that stopped waiting for its
     * predecessor — would slip past the separate tests and break the guarantee.
     *
     * So this test holds the old write at the gate, disposes the old entry (its screen
     * scope and everything it owns), types a newer title into the detail that is opened
     * after it, and only then lets the old write through. The old write has to land, the
     * newer one has to land after it, and the task has to end up with the newer title.
     */
    @Test
    fun `the delayed write lands after the disposal and the newer edit still wins`() =
        runTest {
            val fakes = SlotFakes(taskRepository = { GatedTaskRepository(it) })
            val repo = fakes.taskRepo as GatedTaskRepository
            repo.seed(task("t1", title = "Original"))
            val writer = TaskDetailDraftWriter(backgroundScope)

            // Two details of the same task, one after the other.
            val first = detailSlot(fakes, repo, writer, title = "Edited")
            val second = detailSlot(fakes, repo, writer, title = "Edited again")
            runCurrent()

            // The first detail leaves: its write starts and waits at the gate.
            first.slot.flush()
            runCurrent()
            assertEquals(1, repo.writes, "the flush has to start the write")

            // The entry is gone: the screen scope that owned the draft is cancelled.
            first.screenScope.close()

            // The task is opened again and typed into while the old write waits.
            second.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited again"))
            advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()
            assertEquals(1, repo.writes, "the newer edit has to wait for the delayed write")

            // The old write is let through, and the newer one follows it.
            repo.release()
            pumpTheWrite()

            assertEquals(
                2,
                repo.writes,
                "both writes have to land — the disposal's and the newer edit's",
            )
            assertEquals(
                "Edited again",
                repo.tasks.value["t1"]?.title,
                "the newer edit has to win, even though the old write was already in flight",
            )
        }

    /**
     * The description is a draft of the task too, so the disposal owes it the same
     * write it owes the title.
     */
    @Test
    fun `the disposal's write lands the description too`() =
        runTest {
            val fakes = SlotFakes(taskRepository = { GatedTaskRepository(it) })
            val repo = fakes.taskRepo as GatedTaskRepository
            val stored = task("t1", title = "Original").copy(description = "Old", descriptionHtml = "<p>Old</p>")
            repo.seed(stored)
            val screenScope = screenScope()
            val slot =
                TaskDraftSlot(
                    core = fakes.core(),
                    context = fakes.context(),
                    scope = screenScope,
                    writer = TaskDetailDraftWriter(backgroundScope),
                    taskFlow = TaskSource(stored).state,
                    onError = {},
                )
            slot.seed("Original", "<p>Old</p>")
            runCurrent()
            slot.onIntent(TaskDetailIntent.Domain.DescriptionChanged("<p>New</p>"))

            // The disposal: the flush runs, and the write it starts waits at the gate.
            slot.flush()
            runCurrent()
            assertEquals(1, repo.writes, "the flush has to start the write")

            // The entry is gone, and with it the screen that owned the draft.
            screenScope.close()

            // The write is released, and it lands.
            repo.release()
            pumpTheWrite()

            assertEquals(
                "New",
                repo.tasks.value["t1"]?.description,
                "the description has to survive the disposal that destroyed its screen",
            )
        }
}

/**
 * Which write outlives the screen, and what does not.
 *
 * Every write of the draft belongs to the writer: the one an entry's disposal asks
 * for and the one a debounce starts after a keystroke. That is the whole point of the
 * writer — a write on the screen's scope would be cancelled by the very
 * disposal that asks for it. What must *not* outlive the screen is the screen's own
 * reaction to the write: a ViewModel that has been torn down has no business being
 * told that a write landed.
 */
@Tag("fast")
class DraftWriteLifecycleTest {
    /**
     * An ordinary write belongs to the writer, like the write a disposal asks for.
     *
     * The debounce that follows a keystroke starts a write of the draft, and that
     * write is the draft's write: it belongs to the writer, so it lands even when the
     * screen that typed it is gone. A write on the screen's own scope would be
     * cancelled by the very disposal that flushes the draft — and that disposal is
     * one of the callers of the write.
     */
    @Test
    fun `an ordinary write belongs to the writer and outlives the screen`() =
        runTest {
            val draft = pendingDraft()

            advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()
            assertEquals(1, draft.repo.writes, "the debounce has to start the write")

            // The screen is gone, and the write it started goes on without it.
            draft.screenScope.close()
            draft.repo.release()
            pumpTheWrite()

            assertEquals(
                "Edited",
                draft.repo.tasks.value["t1"]
                    ?.title,
                "the write belongs to the writer, so it lands even when the screen is gone",
            )
        }

    @Test
    fun `a write that outlives the screen does not report to it`() =
        runTest {
            var saved = 0
            val draft = pendingDraft(onSaved = { saved++ })

            // The disposal's flush: the write goes to the writer's scope.
            draft.slot.flush()
            runCurrent()
            assertEquals(1, draft.repo.writes, "the flush has to start the write")

            // The screen is gone before the write lands.
            draft.screenScope.close()
            draft.repo.release()
            pumpTheWrite()

            assertEquals(
                "Edited",
                draft.repo.tasks.value["t1"]
                    ?.title,
                "the write the disposal asked for has to land",
            )
            assertEquals(
                0,
                saved,
                "a screen that is no longer there must not be told that a write landed",
            )
        }
}

/**
 * A detail screen with a typed title, and the write that title's flush starts
 * held open at the repository.
 */
private fun TestScope.pendingDraft(onSaved: () -> Unit = {}): PendingDraft<GatedTaskRepository> {
    val fakes = SlotFakes(taskRepository = { GatedTaskRepository(it) })
    val repo = fakes.taskRepo as GatedTaskRepository
    repo.seed(task("t1", title = "Original"))
    val screenScope = screenScope()
    val slot =
        TaskDraftSlot(
            core = fakes.core(),
            context = fakes.context(),
            scope = screenScope,
            writer = TaskDetailDraftWriter(backgroundScope),
            taskFlow = TaskSource(task("t1", title = "Original")).state,
            onError = {},
            onSaved = onSaved,
        )
    slot.seed("Original", "")
    // The collector has to be listening before the edit reaches it: the flow has no
    // replay, so an edit typed before the subscription is dropped.
    runCurrent()
    slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
    return PendingDraft(repo, slot, screenScope)
}

/**
 * A detail screen that holds [title] in its draft.
 *
 * The draft is seeded rather than typed: a seeded draft owes no debounced write, so
 * the only write the test sees is the one it asks for.
 */
private fun <T : FakeTaskRepository> TestScope.detailSlot(
    fakes: SlotFakes,
    repo: T,
    writer: TaskDetailDraftWriter,
    title: String,
): PendingDraft<T> {
    val screenScope = screenScope()
    val slot =
        TaskDraftSlot(
            core = fakes.core(),
            context = fakes.context(),
            scope = screenScope,
            writer = writer,
            taskFlow = TaskSource(task("t1", title = "Original")).state,
            onError = {},
        )
    // The draft is seeded with the row's own title and the edit is typed: a seeded
    // draft is clean, and a clean draft owes no write. The edit the person made is
    // what the flush has to carry.
    slot.seed(STORED_TITLE, "")
    slot.onIntent(TaskDetailIntent.Domain.TitleChanged(title))
    return PendingDraft(repo, slot, screenScope)
}

/**
 * The screen's own scope.
 *
 * It gets its own [Job] on purpose — a scope that shares the writer's job would take
 * the write down with it, and the test would prove nothing.
 */
private fun TestScope.screenScope(): AutoCloseableCoroutineScope =
    testSlotScope(
        CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job])),
    )

/**
 * Lets the released write run.
 *
 * The write lives on the writer's scope, which in the test is the background scope —
 * and `advanceUntilIdle` stops as soon as only background work is left, so it would
 * return before the write had landed. The pump the slot tests use runs it: advance a
 * tick, then run what is due.
 */
private fun TestScope.pumpTheWrite() {
    advanceTimeBy(1)
    runCurrent()
}

/** Virtual time past the 300ms debounce the slot is configured with. */
private const val DEBOUNCE_PLUS_SETTLE = 400L

/** The title the row holds; the draft is seeded with it and edited away from it. */
private const val STORED_TITLE = "Original"

/** The screen, its draft, and the write that is waiting to be let through. */
private class PendingDraft<T : FakeTaskRepository>(
    val repo: T,
    val slot: TaskDraftSlot,
    val screenScope: AutoCloseableCoroutineScope,
)

/**
 * A repository that records the title of every write that reached it.
 *
 * The order of the titles is the order the writes landed in — which is what says
 * whether the older value won or the newer one did.
 */
private class RecordingTaskRepository(currentUser: ProfileAwareCurrentUser) :
    FakeTaskRepository(explicitCurrentUser = currentUser) {
    /** The title of every write, in the order the writes landed. */
    val titles = mutableListOf<String>()

    override suspend fun update(item: Task): Result<Task> {
        titles += item.title
        return super.update(item)
    }

    override suspend fun updateWith(
        id: TaskId,
        transform: (Task) -> Task,
    ): Result<Task> {
        val result = super.updateWith(id, transform)
        result.getOrNull()?.let { titles += it.title }
        return result
    }
}

/**
 * A repository whose writes wait for the test to let them through.
 *
 * The gate is the whole point: the write is *in flight* while the entry that asked
 * for it is destroyed, so a write that belonged to that entry would be cancelled
 * with it and the title would be lost.
 */
private class GatedTaskRepository(currentUser: ProfileAwareCurrentUser) :
    FakeTaskRepository(explicitCurrentUser = currentUser) {
    private val gate = CompletableDeferred<Unit>()

    /** How many writes reached the repository. */
    var writes = 0
        private set

    /** Lets the held write through. */
    fun release() {
        gate.complete(Unit)
    }

    override suspend fun update(item: Task): Result<Task> {
        writes++
        gate.await()
        return super.update(item)
    }

    override suspend fun updateWith(
        id: TaskId,
        transform: (Task) -> Task,
    ): Result<Task> {
        writes++
        gate.await()
        return super.updateWith(id, transform)
    }
}
