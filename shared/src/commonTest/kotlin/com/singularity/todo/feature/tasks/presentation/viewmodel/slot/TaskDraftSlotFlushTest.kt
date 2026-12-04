@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.RecordingCrashReportingPort
import io.qameta.allure.Epic
import io.qameta.allure.Feature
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

    override suspend fun update(item: Task): Result<Task> {
        updateCalls++
        return super.update(item)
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
    return Harness(screenScope = screenScope, writerScope = writerScope)
}

private const val ORIGINAL_TITLE = "Original"
private const val BODY_HTML = "<p>Body</p>"
private const val NEW_BODY_HTML = "<p>New body</p>"
private const val DEBOUNCE_PLUS_SETTLE = 400L
private const val DRAFT_WRITE_FAILURE_ISSUE_KEY = "task.draft_write_failed"
