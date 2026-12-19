@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Cancellation and fatal-error propagation for the reminders slot.
 *
 * `onIntent` only does `scope.launch`; it never throws synchronously, so an exception cannot be
 * caught by wrapping `onIntent` + `runCurrent()` in `runCatching`. The fire-and-forget job reports
 * through its scope: a fatal `Error` (which the production `catch (e: Exception)` deliberately does
 * not catch) reaches the [CoroutineExceptionHandler], while a rethrown `CancellationException` is
 * normal child-job cancellation and is *not* delivered to the handler.
 *
 * The detached launch does not expose its child [Job], but the exceptions injected through the
 * fakes are the exact objects production mutates (suppressed exceptions) and rethrows, so their
 * `suppressedExceptions` are directly assertable after the test dispatcher settles.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
@Epic("Tasks")
@Feature("Presentation")
class TaskRemindersSlotCancellationTest {
    @Test
    fun `cancellation during scheduling new reminder rolls back row and timer`() =
        runTest {
            val fakes = SlotFakes()
            fakes.scheduler.scheduleError = kotlinx.coroutines.CancellationException("cancelled")
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = reminderSlotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertTrue(errors.isEmpty(), "cancellation must propagate, not be surfaced as user error")
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "cancelled new reminder must not leave a saved-but-unscheduled row",
            )
            assertEquals(1, fakes.scheduler.scheduled.size, "scheduler was attempted once")
            assertEquals(
                1,
                fakes.scheduler.cancelledIds.size,
                "partial timer creation must be cancelled during compensation",
            )
            assertEquals(
                fakes.scheduler.scheduled
                    .single()
                    .id,
                fakes.scheduler.cancelledIds.single(),
            )
        }

    @Test
    fun `cancellation during reschedule restores previous reminder and schedule`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = reminderSlotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()
            val original =
                fakes.reminderRepo.reminders.value.values
                    .single()

            fakes.scheduler.scheduleErrors = mutableListOf(kotlinx.coroutines.CancellationException("cancelled"), null)
            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.ONE_HOUR))
            runCurrent()

            assertTrue(errors.isEmpty(), "cancellation must propagate, not be surfaced as user error")
            val restored =
                fakes.reminderRepo.reminders.value.values
                    .single()
            assertEquals(original.id, restored.id)
            assertEquals(original.offsetMinutes, restored.offsetMinutes)
            assertEquals(original.fireAt, restored.fireAt)
            assertEquals(
                3,
                fakes.scheduler.scheduled.size,
                "initial + cancelled replacement + restored previous schedule",
            )
            assertEquals(
                original.fireAt,
                fakes.scheduler.scheduled
                    .last()
                    .fireAt,
            )
        }

    @Test
    fun `fatal error during scheduling is not converted into reminder error`() =
        runTest {
            val fakes = SlotFakes()
            val fatal = AssertionError("fatal")
            fakes.scheduler.scheduleError = fatal
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val uncaught = mutableListOf<Throwable>()
            val slotScope =
                CoroutineScope(
                    StandardTestDispatcher(testScheduler) +
                        SupervisorJob(backgroundScope.coroutineContext[Job]) +
                        CoroutineExceptionHandler { _, throwable -> uncaught += throwable },
                )
            val slot = reminderSlotCapturingErrors(fakes, source, slotScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertTrue(
                uncaught.any { it === fatal },
                "fatal Error must reach the uncaught exception handler unchanged, got: $uncaught",
            )
            assertTrue(errors.isEmpty(), "fatal Error must not be reported as normal reminder failure")
        }

    @Test
    fun `rollback cancellation preserves original error and surfaces explicit failure`() =
        runTest {
            val fakes = SlotFakes()
            val scheduleFailure = IllegalStateException("systemd-run failed")
            fakes.scheduler.scheduleError = scheduleFailure
            val compensationCancellation = kotlinx.coroutines.CancellationException("db cancelled")
            fakes.reminderRepo.deleteException = compensationCancellation
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val uncaught = mutableListOf<Throwable>()
            val slotScope =
                CoroutineScope(
                    StandardTestDispatcher(testScheduler) +
                        SupervisorJob(backgroundScope.coroutineContext[Job]) +
                        CoroutineExceptionHandler { _, throwable -> uncaught += throwable },
                )
            val slot = reminderSlotCapturingErrors(fakes, source, slotScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            // Rule B: the ORIGINAL failure was an ordinary IllegalStateException, so this
            // coroutine is not genuinely being cancelled. The CancellationException thrown by
            // the compensation delete is a compensation-internal failure; it must NOT be
            // promoted over the original error or masquerade as job cancellation. The original
            // failure stays primary, the compensation CE is suppressed onto it, and the normal
            // compensation-failure message is surfaced through onError.
            assertTrue(
                uncaught.isEmpty(),
                "a compensation-internal CE after an ordinary schedule failure must not be delivered " +
                    "as an uncaught Error or cancel the job: $uncaught",
            )
            assertEquals(
                listOf("Failed to set reminder and failed to roll back saved reminder"),
                errors,
                "the normal compensation-failure path must surface the rollback error instead of " +
                    "swallowing the user-facing message as cancellation",
            )
            assertTrue(
                scheduleFailure.suppressedExceptions.any { it === compensationCancellation },
                "the compensation CE must be suppressed onto the original schedule failure, which " +
                    "stays primary; suppressed=${scheduleFailure.suppressedExceptions}",
            )
            assertTrue(
                compensationCancellation.suppressedExceptions.none { it === scheduleFailure },
                "the compensation CE must not carry the original error as its own suppressed primary " +
                    "(that would promote the CE over the original failure); " +
                    "compensation suppressed=${compensationCancellation.suppressedExceptions}",
            )
            // The cancelled rollback interrupted the delete before it removed the row, so the
            // upserted reminder remains rather than being silently deleted.
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isNotEmpty(),
                "a rollback cancelled before it deleted the row must not silently complete the delete",
            )
        }

    @Test
    fun `cancellation during compensation keeps original cancellation primary`() =
        runTest {
            val fakes = SlotFakes()
            val scheduleCancellation = kotlinx.coroutines.CancellationException("schedule cancelled")
            fakes.scheduler.scheduleError = scheduleCancellation
            val dbDeleteFailure = IllegalStateException("db delete failed")
            fakes.reminderRepo.deleteOverride = Result.failure(dbDeleteFailure)
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val uncaught = mutableListOf<Throwable>()
            val slotScope =
                CoroutineScope(
                    StandardTestDispatcher(testScheduler) +
                        SupervisorJob(backgroundScope.coroutineContext[Job]) +
                        CoroutineExceptionHandler { _, throwable -> uncaught += throwable },
                )
            val slot = reminderSlotCapturingErrors(fakes, source, slotScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            // The original schedule CE is rethrown (primary); the compensation delete failure is
            // captured and added as suppressed, never promoted to the primary exception.
            assertTrue(
                uncaught.isEmpty(),
                "a rethrown CancellationException is normal child cancellation, not an uncaught Error: $uncaught",
            )
            assertTrue(errors.isEmpty())
            assertEquals("schedule cancelled", scheduleCancellation.message)
            assertTrue(
                scheduleCancellation.suppressedExceptions.any {
                    it is IllegalStateException && it.message == "db delete failed"
                },
                "compensation error must be preserved as suppressed, not promoted to primary; " +
                    "suppressed=${scheduleCancellation.suppressedExceptions}",
            )
        }
}
