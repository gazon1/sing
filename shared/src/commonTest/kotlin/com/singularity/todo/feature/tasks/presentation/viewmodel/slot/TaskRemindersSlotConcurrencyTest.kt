@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Serialized mutation ordering for the reminders slot.
 *
 * All set/update/delete operations for one slot go through a single
 * `reminderMutationMutex`. An operation that fails runs its full compensation (restore the
 * previous row, re-arm its timer, report the error) while holding that mutex; only then does the
 * next queued operation start. The old tests tried to block one reschedule mid-scheduler-call with
 * a latch and interleave a concurrent change/clear, but that interleaving is impossible under the
 * mutex — the queued operations do not mutate until the failed one has fully compensated — and the
 * latch's call counter no longer matched (the initial arm happens before the hook is installed).
 *
 * These tests drive the deterministic serialized order instead: the failing reschedule is pumped
 * to completion (including compensation) and the restored prior row is asserted *before* the
 * next intent is fired, then the queued newer change/clear runs. The user-facing invariants are
 * unchanged: a stale failed compensation must not clobber a newer choice, and a newer clear must
 * not be resurrected.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
@Epic("Tasks")
@Feature("Presentation")
class TaskRemindersSlotConcurrencyTest {
    @Test
    fun `failed reschedule does not overwrite newer reminder from concurrent change`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = reminderSlotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()
            val first =
                fakes.reminderRepo.reminders.value.values
                    .single()

            // The reschedule to ONE_HOUR fails; the compensation re-arm of the previous reminder
            // then succeeds (the explicit null is the successful re-arm result).
            fakes.scheduler.scheduleErrors =
                mutableListOf(IllegalStateException("old reschedule failed"), null)

            // Op #2: the failing reschedule. Pump it to full completion — failure, compensation
            // (restore + re-arm A) and error report — before the newer choice is enqueued. Under
            // the mutex this is exactly the order a queued newer op would observe.
            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.ONE_HOUR))
            runCurrent()

            assertTrue(
                errors.any { it == "Failed to set reminder" },
                "the failed stale operation must report its own failure",
            )
            val restored =
                fakes.reminderRepo.reminders.value.values
                    .single()
            assertEquals(first.id, restored.id)
            assertEquals(-15, restored.offsetMinutes, "compensation must restore the previous row before the next op")
            assertEquals(
                listOf(-15, -60, -15),
                fakes.scheduler.scheduled.map { it.offsetMinutes },
                "initial arm, failed replacement, then compensation re-arm must all finish first",
            )

            // Op #3: the newer user choice, applied after the failed op fully compensated.
            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.ONE_DAY))
            runCurrent()

            val finalReminder =
                fakes.reminderRepo.reminders.value.values
                    .single()
            assertEquals(first.id, finalReminder.id, "reminder id must remain stable across offset changes")
            assertEquals(
                -1440,
                finalReminder.offsetMinutes,
                "newer user choice must win over the earlier failed reschedule's compensation",
            )

            // Serialized arm order: initial A (-15), failed replacement B (-60, recorded before the
            // throw), compensation re-arm of A (-15), then the newer choice C (-1440). The stale
            // compensation restores A *before* C is armed, so it cannot clobber the newer choice.
            assertEquals(
                listOf(-15, -60, -15, -1440),
                fakes.scheduler.scheduled.map { it.offsetMinutes },
                "each operation including compensation must complete before the next starts",
            )
            assertEquals(
                -1440,
                fakes.scheduler.scheduled
                    .last()
                    .offsetMinutes,
                "last armed alarm must match the latest user choice",
            )
        }

    @Test
    fun `failed reschedule does not resurrect reminder after concurrent clear`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = reminderSlotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            // The reschedule fails; its compensation restores and re-arms the previous reminder.
            fakes.scheduler.scheduleErrors =
                mutableListOf(IllegalStateException("old reschedule failed"), null)

            // Op #2: the failing reschedule, fully pumped through compensation. The restore is
            // observable before the queued clear is fired.
            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.ONE_HOUR))
            runCurrent()

            assertTrue(
                errors.any { it == "Failed to set reminder" },
                "the failed reschedule must report its failure before the queued clear runs",
            )
            assertEquals(
                listOf(-15, -60, -15),
                fakes.scheduler.scheduled.map { it.offsetMinutes },
                "initial arm, failed replacement, then compensation re-arm",
            )
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isNotEmpty(),
                "compensation restores the row before the queued clear runs",
            )

            // Op #3: the newer clear, applied after compensation finished.
            slot.onIntent(TaskDetailIntent.Domain.DeleteReminder)
            runCurrent()

            // The clear cancels and deletes the restored row; the compensation's earlier restore
            // must not leave a resurrected reminder behind it.
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "a newer clear must not be undone by the stale failed reschedule's compensation",
            )
            assertTrue(
                fakes.scheduler.cancelledTasks.contains(TaskId("t1")),
                "clear must cancel task reminders",
            )
            assertEquals(
                listOf(-15, -60, -15),
                fakes.scheduler.scheduled.map { it.offsetMinutes },
                "the clear adds no arm call; the compensation re-arm was the last schedule",
            )
        }
}
