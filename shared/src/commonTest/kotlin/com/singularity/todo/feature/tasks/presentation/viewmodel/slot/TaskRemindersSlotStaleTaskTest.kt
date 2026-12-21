@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.util.dueInstant
import com.singularity.todo.test.fakes.TEST_TZ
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
import kotlin.test.assertTrue

/**
 * The reminder is computed from the task as it is **when the write happens**.
 *
 * The slot waits for the shared reminder lock before it writes. A task it read before the
 * wait describes a moment that may be gone by then: the calendar sync moves the task
 * while the slot is queued, and the sync's move is exactly what the lock is there to
 * serialize.
 *
 * So the task is read from the repository *inside* the lock. The lock makes the owners
 * serial; it does not refresh a value that was read before it was taken — a reminder
 * counted back from a stale due moment is a reminder the user never chose, and it fires
 * at a moment the task no longer has.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
@Epic("Tasks")
@Feature("Presentation")
class TaskRemindersSlotStaleTaskTest {
    @Test
    fun `the reminder counts back from the task as it is when the lock is taken`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1").copy(dueDate = DUE, dueTime = AT_NINE))
            val slot = reminderSlot(fakes, source, backgroundScope)
            runCurrent()

            // The lock is held by somebody else: the slot's write has to wait for it.
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder =
                backgroundScope.launch {
                    fakes.reminderMutationCoordinator.mutate {
                        held.complete(Unit)
                        release.await()
                    }
                }
            held.await()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()
            assertTrue(
                fakes.scheduler.scheduled.isEmpty(),
                "the slot must wait for the lock before it writes anything",
            )

            // The calendar sync moves the task while the slot is queued.
            fakes.taskRepo.seed(
                task("t1").copy(dueDate = NEAR_DUE_DATE, dueTime = TWELVE_SIXTEEN),
            )

            release.complete(Unit)
            holder.join()
            runCurrent()

            val scheduled = fakes.scheduler.scheduled.single()
            assertEquals(
                dueInstant(NEAR_DUE_DATE, TWELVE_SIXTEEN, ReminderOffset.FIFTEEN_MIN, TEST_TZ.current()),
                scheduled.fireAt,
                "the reminder must count back from the due moment the task has now",
            )
        }

    /**
     * A task that is gone is not a reminder to set.
     *
     * The row is what the reminder is derived from, so a task that no longer exists has
     * no due moment to count back from. Writing one anyway would store a row that fires
     * at a moment nobody chose, and the alarm behind it would deliver it.
     */
    @Test
    fun `no reminder is written for a task that is gone`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(null)
            val slot = reminderSlot(fakes, source, backgroundScope)
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "a reminder without a task is a row nobody can explain",
            )
            assertTrue(fakes.scheduler.scheduled.isEmpty(), "and no alarm behind it")
        }
}
