@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.RecordingCrashReportingPort
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Covers the flush of the task detail's draft: one write for two fields, one signal
 * per write, and a failed write that is reported even when nobody is left to tell.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
@Epic("Tasks")
@Feature("Presentation")
class TaskDraftSlotFlushTest {
    @Test
    fun `a flush writes the title and the description in one update`() =
        runTest {
            val harness = harness(backgroundScope, testScheduler)
            harness.slot.seed(ORIGINAL_TITLE, BODY_HTML)
            harness.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
            harness.slot.onIntent(TaskDetailIntent.Domain.DescriptionChanged(NEW_BODY_HTML))
            runCurrent()

            val result = harness.slot.flush().await()

            assertTrue(result.isSuccess)
            assertEquals(1, harness.counting.updateCalls, "both fields are one write of the row")
            val stored = harness.stored()
            assertEquals("Edited", stored?.title)
            assertEquals(NEW_BODY_HTML, stored?.descriptionHtml)
        }

    @Test
    fun `a flush of the description keeps the stored title`() =
        runTest {
            val harness = harness(backgroundScope, testScheduler)
            harness.slot.seed(ORIGINAL_TITLE, BODY_HTML)
            harness.slot.onIntent(TaskDetailIntent.Domain.DescriptionChanged(NEW_BODY_HTML))
            runCurrent()

            harness.slot.flush().await()

            val stored = harness.stored()
            assertEquals(ORIGINAL_TITLE, stored?.title, "the title the user did not touch survives")
            assertEquals(NEW_BODY_HTML, stored?.descriptionHtml)
        }

    @Test
    fun `a flush of the title keeps the stored description`() =
        runTest {
            val harness = harness(backgroundScope, testScheduler)
            harness.slot.seed(ORIGINAL_TITLE, BODY_HTML)
            harness.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
            runCurrent()

            harness.slot.flush().await()

            val stored = harness.stored()
            assertEquals("Edited", stored?.title)
            assertEquals(BODY_HTML, stored?.descriptionHtml, "the description the user did not touch survives")
        }

    @Test
    fun `one flush signs one success`() =
        runTest {
            val harness = harness(backgroundScope, testScheduler)
            harness.slot.seed(ORIGINAL_TITLE, BODY_HTML)
            harness.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
            runCurrent()

            harness.slot.flush().await()
            // Past the debounce window: the pending write the flush took over must not
            // wake up and write the same text a second time.
            testScheduler.advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()

            assertEquals(1, harness.saves.size, "one write is one success")
            assertEquals(1, harness.counting.updateCalls)
        }

    @Test
    fun `a failed flush signs one failure`() =
        runTest {
            val harness = harness(backgroundScope, testScheduler)
            harness.fakes.taskRepo.updateOverride = Result.failure(IllegalStateException("store is down"))
            harness.slot.seed(ORIGINAL_TITLE, BODY_HTML)
            harness.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
            runCurrent()

            val result = harness.slot.flush().await()

            assertTrue(result.isFailure)
            assertEquals(1, harness.errors.size, "one failed write is one failure")
        }

    @Test
    fun `a failed flush is reported when the screen is gone`() =
        runTest {
            val harness = harness(backgroundScope, testScheduler)
            harness.fakes.taskRepo.updateOverride = Result.failure(IllegalStateException("store is down"))
            harness.slot.seed(ORIGINAL_TITLE, BODY_HTML)
            harness.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
            runCurrent()
            // The entry is gone: the write it owed outlives it, and so does the report
            // of that write failing.
            harness.screenScope.close()

            val result = harness.slot.flush().await()

            assertTrue(result.isFailure)
            assertEquals(1, harness.reporter.reports.size, "a lost edit is still a report")
            assertEquals(
                DRAFT_WRITE_FAILURE_ISSUE_KEY,
                harness.reporter.reports
                    .first()
                    .second,
            )
            assertTrue(harness.errors.isEmpty(), "a screen that is gone is not told anything")
        }

    @Test
    fun `a successful flush is not reported as a failure`() =
        runTest {
            val harness = harness(backgroundScope, testScheduler)
            harness.slot.seed(ORIGINAL_TITLE, BODY_HTML)
            harness.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
            runCurrent()

            harness.slot.flush().await()

            assertTrue(harness.reporter.reports.isEmpty(), "a write that landed is not a report")
        }

    @Test
    fun `a failed flush of two fields is reported once`() =
        runTest {
            val harness = harness(backgroundScope, testScheduler)
            harness.fakes.taskRepo.updateOverride = Result.failure(IllegalStateException("store is down"))
            harness.slot.seed(ORIGINAL_TITLE, BODY_HTML)
            harness.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
            harness.slot.onIntent(TaskDetailIntent.Domain.DescriptionChanged(NEW_BODY_HTML))
            runCurrent()

            harness.slot.flush().await()

            assertEquals(1, harness.reporter.reports.size, "one failed write is one report")
            assertEquals(1, harness.errors.size)
            val stored = harness.stored()
            assertEquals(ORIGINAL_TITLE, stored?.title, "a refused write changes nothing")
            assertEquals(BODY_HTML, stored?.descriptionHtml)
        }

    @Test
    fun `the same flush asked twice writes once and reports once`() =
        runTest {
            val harness = harness(backgroundScope, testScheduler)
            harness.fakes.taskRepo.updateOverride = Result.failure(IllegalStateException("store is down"))
            harness.slot.seed(ORIGINAL_TITLE, BODY_HTML)
            harness.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
            runCurrent()

            // The navigation asks for the flush and the disposal asks for it again.
            val first = harness.slot.flush()
            val second = harness.slot.flush()
            assertSame(first, second, "the second ask is the write the first one started")

            first.await()

            assertEquals(1, harness.counting.updateCalls)
            assertEquals(1, harness.reporter.reports.size)
        }

    /**
     * The debounced write is already running when the flush arrives.
     *
     * The flush is not a second write of the same draft: it takes the running write
     * over and waits for it. Two writes of one row would let the one that lands last
     * revert the other, and two "saved" pulses would say one edit twice.
     */
    @Test
    fun `a flush takes over the debounced write that is still running`() =
        runTest {
            val harness = harness(backgroundScope, testScheduler)
            harness.holdWrites()
            harness.slot.seed(ORIGINAL_TITLE, BODY_HTML)
            harness.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
            runCurrent()
            testScheduler.advanceTimeBy(DEBOUNCE)
            runCurrent()

            assertEquals(1, harness.counting.updateCalls, "the debounced write is running")

            val flushed = harness.slot.flush()
            runCurrent()

            assertEquals(
                1,
                harness.counting.updateCalls,
                "the flush must take the running write over, not start a second one",
            )

            harness.releaseWrites()
            val result = flushed.await()

            assertTrue(result.isSuccess)
            assertEquals(1, harness.counting.updateCalls, "one draft, one write")
            assertEquals(1, harness.saves.size, "one write is one success")
            assertEquals("Edited", harness.stored()?.title)
        }

    /**
     * The edit is emitted, but the collector has not handled it yet.
     *
     * The draft holds the text from the keystroke, so the flush writes it. The
     * collector handles the emission afterwards and the debounce wakes up — and it
     * finds the draft already written.
     */
    @Test
    fun `a flush asked before the collector handled the edit writes the draft once`() =
        runTest {
            val harness = harness(backgroundScope, testScheduler)
            harness.slot.seed(ORIGINAL_TITLE, BODY_HTML)
            harness.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))

            val result = harness.slot.flush().await()

            assertTrue(result.isSuccess)
            assertEquals(1, harness.counting.updateCalls, "the flush wrote the draft")

            // The collector handles the emission now, and the debounce wakes up.
            runCurrent()
            testScheduler.advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()

            assertEquals(
                1,
                harness.counting.updateCalls,
                "the debounce must not write the draft the flush has already written",
            )
            assertEquals(1, harness.saves.size, "one write is one success")
            assertEquals("Edited", harness.stored()?.title)
        }

    /**
     * The debounced write is still in the queue when the flush arrives.
     *
     * The queue holds one place per target, so the second write waits for the first.
     * The flush finds the write that is on its way and waits for it — a third write
     * of the same draft would land behind it and undo it.
     */
    @Test
    fun `a flush takes over the debounced write that waits in the queue`() =
        runTest {
            val harness = harness(backgroundScope, testScheduler)
            harness.holdWrites()
            harness.slot.seed(ORIGINAL_TITLE, BODY_HTML)

            // The first edit takes the queue and waits at the repository.
            harness.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("First"))
            runCurrent()
            testScheduler.advanceTimeBy(DEBOUNCE)
            runCurrent()
            assertEquals(1, harness.counting.updateCalls, "the first write is running")

            // The second edit is queued behind it.
            harness.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Second"))
            runCurrent()
            testScheduler.advanceTimeBy(DEBOUNCE)
            runCurrent()
            assertEquals(1, harness.counting.updateCalls, "the second write waits in the queue")

            val flushed = harness.slot.flush()
            runCurrent()

            assertEquals(
                1,
                harness.counting.updateCalls,
                "the flush must not write the draft a third time",
            )

            harness.releaseWrites()
            val result = flushed.await()

            assertTrue(result.isSuccess)
            assertEquals(
                2,
                harness.counting.updateCalls,
                "the queued write lands, and no third write follows it",
            )
            assertEquals("Second", harness.stored()?.title)
        }

    /**
     * A refused write is tried again by the flush.
     *
     * The flush is the last chance the edit has, so it tries again — and each attempt
     * is one attempt: one report per refused write, not one per caller.
     */
    @Test
    fun `a flush tries again the debounced write that was refused`() =
        runTest {
            val harness = harness(backgroundScope, testScheduler)
            harness.fakes.taskRepo.updateOverride = Result.failure(IllegalStateException("store is down"))
            harness.slot.seed(ORIGINAL_TITLE, BODY_HTML)
            harness.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
            runCurrent()
            testScheduler.advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()

            assertEquals(1, harness.counting.updateCalls, "the debounced write was refused")
            assertEquals(1, harness.reporter.reports.size, "one refused write is one report")

            val result = harness.slot.flush().await()

            assertTrue(result.isFailure)
            assertEquals(2, harness.counting.updateCalls, "the flush tries the draft again")
            assertEquals(2, harness.reporter.reports.size, "one report per attempt")
        }

    /**
     * A refused flush is not written again by the debounce that wakes up later.
     *
     * The edit was emitted before the collector handled it, so the collector's debounce
     * wakes up *after* the flush. The flush's write was refused, and a value that was
     * already tried is not tried again behind the user's back — the user was told. The
     * explicit flush is the one that tries again: it is the last chance the edit has.
     */
    @Test
    fun `a refused flush is not written again by the debounce that wakes up later`() =
        runTest {
            val harness = harness(backgroundScope, testScheduler)
            harness.fakes.taskRepo.updateOverride = Result.failure(IllegalStateException("store is down"))
            harness.slot.seed(ORIGINAL_TITLE, BODY_HTML)
            // The edit is emitted, but the collector has not handled it yet.
            harness.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))

            val result = harness.slot.flush().await()

            assertTrue(result.isFailure)
            assertEquals(1, harness.counting.updateCalls, "the flush wrote the draft")
            assertEquals(1, harness.reporter.reports.size, "one refused write is one report")

            // The collector handles the emission now, and the debounce wakes up.
            runCurrent()
            testScheduler.advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()

            assertEquals(
                1,
                harness.counting.updateCalls,
                "the debounce must not try the refused value again",
            )
            assertEquals(1, harness.reporter.reports.size, "one refused write is one report")

            // The explicit flush tries again.
            val retry = harness.slot.flush().await()

            assertTrue(retry.isFailure)
            assertEquals(2, harness.counting.updateCalls, "the explicit flush tries the draft again")
            assertEquals(2, harness.reporter.reports.size, "one report per attempt")
        }

    /**
     * Two flushes after a refusal are one attempt and one report.
     *
     * The navigation asks for the flush and the disposal asks for it again. The retry is
     * one write: the second ask finds it on its way and waits for it instead of starting
     * a second attempt. Both callers see the same outcome, and the attempt is reported
     * once.
     */
    @Test
    fun `two flushes after a refusal are one attempt and one report`() =
        runTest {
            val harness = harness(backgroundScope, testScheduler)
            harness.fakes.taskRepo.updateOverride = Result.failure(IllegalStateException("store is down"))
            harness.slot.seed(ORIGINAL_TITLE, BODY_HTML)
            harness.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
            runCurrent()
            testScheduler.advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()

            assertEquals(1, harness.counting.updateCalls, "the debounced write was refused")
            assertEquals(1, harness.reporter.reports.size, "one refused write is one report")

            harness.holdWrites()
            val first = harness.slot.flush()
            val second = harness.slot.flush()
            assertSame(first, second, "the second ask is the retry the first one started")

            harness.releaseWrites()
            val firstResult = first.await()
            val secondResult = second.await()

            assertTrue(firstResult.isFailure)
            assertTrue(secondResult.isFailure)
            assertEquals(2, harness.counting.updateCalls, "the retry is one attempt")
            assertEquals(2, harness.reporter.reports.size, "one report per attempt")
        }

    /**
     * A value the person types again after a refusal is a new edit, and it is written.
     *
     * The debounce does not try a refused value again — the user was told. But the
     * person who types the same words again has made a new edit, and that edit belongs
     * in the repository.
     *
     * The write that follows the refusal lands, so the test sees the edit in the
     * store and not only in a counter: a counter says that a write was asked for, and
     * the store says that the text is there.
     */
    @Test
    fun `a value the person types again after a refusal is written`() =
        runTest {
            val harness = harness(backgroundScope, testScheduler)
            // The first attempt is refused; the write that follows it lands.
            harness.counting.failNextWrite = IllegalStateException("store is down")
            harness.slot.seed(ORIGINAL_TITLE, BODY_HTML)
            harness.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
            runCurrent()
            testScheduler.advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()

            assertEquals(1, harness.counting.updateCalls, "the debounced write was refused")
            assertEquals(1, harness.reporter.reports.size, "one refused write is one report")

            // The person types the same words again. The text is the one that was
            // refused, but the edit is a new one, and it lands.
            harness.slot.onIntent(TaskDetailIntent.Domain.TitleChanged("Edited"))
            runCurrent()
            testScheduler.advanceTimeBy(DEBOUNCE_PLUS_SETTLE)
            runCurrent()

            assertEquals(2, harness.counting.updateCalls, "the new edit is written")
            assertEquals("Edited", harness.stored()?.title, "the new edit did not reach the store")
            assertEquals(1, harness.saves.size, "one write landed")
            assertEquals(1, harness.reporter.reports.size, "the landed write is not a report")
        }
}

/**
 * The task repository that counts the writes it is asked for.
 *
 * A counter rather than an assertion on the stored row: the row cannot tell one write
 * of two fields from two writes of one field.
 */
private class CountingTaskRepository(currentUser: ProfileAwareCurrentUser) :
    FakeTaskRepository(explicitCurrentUser = currentUser) {
    var updateCalls: Int = 0

    /**
     * The gate the writes wait at, while it is set.
     *
     * A write that waits at the repository is a write that is running: it has been
     * asked for and it has not come back yet — the state a flush has to account for.
     */
    var gate: CompletableDeferred<Unit>? = null

    /**
     * The failure the next write fails with, if any.
     *
     * The write after it lands. A test that needs a refusal *and* the write that
     * follows it cannot say that with the repository's own override, which refuses
     * every write.
     */
    var failNextWrite: Throwable? = null

    /**
     * Counts the writes the draft asks the repository for.
     *
     * The count sits on the read-modify-write, because that is the write the
     * draft makes: the repository reads the row, applies the transform and
     * writes it back inside one transaction. The whole-row write is a different
     * write, and counting it would count writes the draft does not make.
     */
    override suspend fun updateWith(
        id: TaskId,
        transform: (Task) -> Task,
    ): Result<Task> {
        updateCalls++
        gate?.await()
        failNextWrite?.let { failure ->
            failNextWrite = null
            return Result.failure(failure)
        }
        return super.updateWith(id, transform)
    }
}

/**
 * The slot under test, with the screen it belongs to and the writer that outlives it.
 *
 * The screen's scope is separate from the writer's on purpose: the write a pop asks for
 * outlives the entry that asked for it, and a test that put both on one scope could not
 * tell the two apart.
 */
private class Harness(
    /** The scope of the screen — closed when the entry is gone. */
    val screenScope: AutoCloseableCoroutineScope,
    /** The scope of the writer — alive as long as the application is. */
    writerScope: CoroutineScope,
) {
    private var countingRepo: CountingTaskRepository? = null

    val fakes =
        SlotFakes(
            taskRepository = { user ->
                CountingTaskRepository(user).also { countingRepo = it }
            },
        )

    val reporter = RecordingCrashReportingPort()
    val errors = mutableListOf<String>()
    val saves = mutableListOf<Unit>()

    private val stored =
        task("t1", title = ORIGINAL_TITLE).copy(
            description = "Body",
            descriptionHtml = BODY_HTML,
        )

    val source = TaskSource(stored)

    val slot =
        TaskDraftSlot(
            core = fakes.core(),
            context = fakes.context(),
            scope = testSlotScope(screenScope),
            writer = TaskDetailDraftWriter(writerScope),
            taskFlow = source.state,
            onError = { errors += it },
            onSaved = { saves += Unit },
            crashReporter = reporter,
        )

    /** The repository the writes go through. */
    val counting: CountingTaskRepository get() = checkNotNull(countingRepo)

    /** Makes the writes wait at the repository until they are released. */
    fun holdWrites() {
        counting.gate = CompletableDeferred()
    }

    /** Lets the held writes through. */
    fun releaseWrites() {
        counting.gate?.complete(Unit)
        counting.gate = null
    }

    /** The row as the store holds it. */
    fun stored(): Task? = fakes.taskRepo.tasks.value["t1"]

    init {
        fakes.taskRepo.seed(stored)
    }
}

/** A slot, its screen, and a writer that outlives the screen. */
private fun harness(
    writerScope: CoroutineScope,
    scheduler: TestCoroutineScheduler,
): Harness {
    val screenScope =
        AutoCloseableCoroutineScope(
            SupervisorJob() + StandardTestDispatcher(scheduler),
        )
    val harness = Harness(screenScope = screenScope, writerScope = writerScope)
    // The collectors of the edits have to be subscribed before the first keystroke:
    // the edit flow carries no replay, so an edit nobody collects is dropped.
    scheduler.runCurrent()
    return harness
}

private const val ORIGINAL_TITLE = "Original"
private const val BODY_HTML = "<p>Body</p>"
private const val NEW_BODY_HTML = "<p>New body</p>"
private const val DEBOUNCE = 300L
private const val DEBOUNCE_PLUS_SETTLE = 400L
private const val DRAFT_WRITE_FAILURE_ISSUE_KEY = "task.draft_write_failed"
