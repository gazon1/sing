@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Real mutual exclusion for reminder mutations.
 *
 * Every set/update/delete goes through the one shared reminder lock
 * (`ReminderMutationCoordinator`). These tests genuinely hold that lock across a suspended
 * scheduler call: the failing replacement arm enters a one-shot [CompletableDeferred] gate while
 * its slot coroutine holds the lock, and
 * only then is a second intent fired. The second coroutine must be queued on the mutex — no
 * repository write and no scheduler call from it — until the first arm fails, runs its
 * `NonCancellable` compensation (restore/delete + re-arm/cancel) and releases the lock. Only
 * then does the queued operation run.
 *
 * That is stronger than driving the first operation to full completion before firing the next:
 * a sequential pump proves serialized order but not mutual exclusion. Holding the lock mid-arm
 * and observing the second op make no progress is the real proof.
 *
 * The gate is precise so it cannot deadlock cleanup: only the intended replacement arm
 * (`offsetMinutes == -60`, the ONE_HOUR reschedule) blocks. The initial arm, the compensation
 * re-arm, cancel and the queued later operation are immediate/non-blocking; the release latch is
 * completed before compensation runs, and any later `await` on an already-completed latch
 * returns at once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
@Epic("Tasks")
@Feature("Presentation")
class TaskRemindersSlotConcurrencyTest {
    /**
     * Arms A, then configures the ONE_HOUR replacement B to block in the scheduler until the
     * test releases [release]. Returns the latch and a signal that B entered the gate.
     */
    private fun SlotFakes.gateReplacementArm(): Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        scheduler.onSchedule = { reminder ->
            if (reminder.offsetMinutes == -60) {
                entered.complete(Unit)
                release.await()
            }
        }
        return entered to release
    }

    @Test
    fun `failed reschedule does not overwrite newer reminder from concurrent change`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = reminderSlotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            // Op #1: the initial future reminder A (-15) arms and its row is stored.
            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()
            val first =
                fakes.reminderRepo.reminders.value.values
                    .single()
            assertEquals(-15, first.offsetMinutes)

            // The replacement B (-60) fails; the compensation re-arm of A then succeeds (the
            // explicit null is the successful re-arm result). The gate blocks B inside the
            // scheduler, while the slot coroutine holds the shared reminder lock.
            fakes.scheduler.scheduleErrors =
                mutableListOf(IllegalStateException("old reschedule failed"), null)
            val (entered, release) = fakes.gateReplacementArm()

            // Op #2: the failing reschedule. Pump until it is blocked in the scheduler.
            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.ONE_HOUR))
            runCurrent()

            assertTrue(entered.isCompleted, "the replacement arm must have entered the blocking gate")
            assertEquals(
                listOf(-15, -60),
                fakes.scheduler.scheduled.map { it.offsetMinutes },
                "only the initial arm and the in-flight blocked replacement are recorded",
            )
            assertTrue(errors.isEmpty(), "the blocked arm has not failed or reported yet")
            // The upsert of B happened before the arm; the repo shows the in-flight replacement.
            assertEquals(
                -60,
                fakes.reminderRepo.reminders.value.values
                    .single()
                    .offsetMinutes,
            )

            // Op #3: a newer user choice (ONE_DAY) fired while B is still blocked holding the mutex.
            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.ONE_DAY))
            runCurrent()

            // Real mutual exclusion: the queued C coroutine is waiting on the mutex and has made
            // no mutation or scheduler call of its own. The repo still shows B (op #2's write),
            // not C, and no third arm was recorded.
            assertEquals(
                -60,
                fakes.reminderRepo.reminders.value.values
                    .single()
                    .offsetMinutes,
                "the queued newer reschedule must not upsert while the failed op holds the mutex",
            )
            assertEquals(
                listOf(-15, -60),
                fakes.scheduler.scheduled.map { it.offsetMinutes },
                "the queued reschedule must not arm while the first op is blocked",
            )
            assertTrue(errors.isEmpty(), "the queued op has not run, so no new error is reported")

            // Release B: it fails, compensation restores A and re-arms it, the mutex is released,
            // and only then does the queued newer reschedule run. The blocked arm's resume, its
            // NonCancellable compensation and the mutex handoff cross several dispatcher
            // resumptions; drain them with runCurrent (virtual time, no real delay), pumping until
            // the serialized arm order settles. Extra pumps after idle are no-ops.
            release.complete(Unit)
            val pumps =
                pumpUntil {
                    fakes.scheduler.scheduled.map { it.offsetMinutes } == listOf(-15, -60, -15, -1440)
                }

            assertTrue(
                errors.any { it == "Failed to set reminder" },
                "the failed stale operation must report its own failure; errors=$errors, " +
                    "scheduled=${fakes.scheduler.scheduled.map { it.offsetMinutes }}, pumps=$pumps",
            )

            // Compensation restored A before the queued op ran; then C won and is the final row.
            val finalReminder =
                fakes.reminderRepo.reminders.value.values
                    .single()
            assertEquals(first.id, finalReminder.id, "reminder id must remain stable across offset changes")
            assertEquals(
                -1440,
                finalReminder.offsetMinutes,
                "newer user choice must win over the earlier failed reschedule's compensation",
            )

            // Serialized arm order: initial A (-15), blocked/failed B (-60, recorded before the
            // throw), compensation re-arm of A (-15), then the queued newer choice C (-1440). The
            // stale compensation restores A *before* C is armed, so it cannot clobber C.
            assertEquals(
                listOf(-15, -60, -15, -1440),
                fakes.scheduler.scheduled.map { it.offsetMinutes },
                "blocked failure + compensation must finish before the queued op arms",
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

            // Op #1: arm A.
            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()
            assertEquals(
                -15,
                fakes.reminderRepo.reminders.value.values
                    .single()
                    .offsetMinutes,
            )

            // The replacement B (-60) fails; its compensation re-arm of A succeeds. Gate B.
            fakes.scheduler.scheduleErrors =
                mutableListOf(IllegalStateException("old reschedule failed"), null)
            val (entered, release) = fakes.gateReplacementArm()

            // Op #2: the failing reschedule, blocked mid-arm with the mutex held.
            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.ONE_HOUR))
            runCurrent()

            assertTrue(entered.isCompleted, "the replacement arm must have entered the blocking gate")
            assertEquals(
                listOf(-15, -60),
                fakes.scheduler.scheduled.map { it.offsetMinutes },
            )
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isNotEmpty(),
                "B was upserted before its arm blocked",
            )

            // Op #3: the newer clear, fired while B is blocked.
            slot.onIntent(TaskDetailIntent.Domain.DeleteReminder)
            runCurrent()

            // The clear is queued on the mutex: it has not cancelled or deleted anything. The
            // repo still holds B (not empty), no task cancel was recorded, and no arm was added.
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isNotEmpty(),
                "a queued clear must not delete while the failed reschedule holds the mutex",
            )
            assertTrue(
                fakes.scheduler.cancelledTasks.isEmpty(),
                "a queued clear must not call cancelByTask before it acquires the mutex",
            )
            assertEquals(
                listOf(-15, -60),
                fakes.scheduler.scheduled.map { it.offsetMinutes },
                "the clear adds no arm; only the blocked first call is recorded",
            )

            // Release B: failure, compensation restores/re-arms A, mutex release, then the queued
            // clear runs. Pump with runCurrent until the clear deletes the restored row (repo
            // empty); the failure + compensation keep the repo non-empty until the clear acquires
            // the mutex, so this also proves the clear ran only after the failed op settled.
            release.complete(Unit)
            val pumps =
                pumpUntil {
                    fakes.reminderRepo.reminders.value
                        .isEmpty()
                }

            assertTrue(
                errors.any { it == "Failed to set reminder" },
                "the failed reschedule must report its failure before the queued clear runs; " +
                    "errors=$errors, scheduled=${fakes.scheduler.scheduled.map { it.offsetMinutes }}, " +
                    "repoKeys=${fakes.reminderRepo.reminders.value.keys}, pumps=$pumps",
            )

            // The clear cancels and deletes the restored row; the compensation's earlier restore
            // must not leave a resurrected reminder behind the clear.
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "a newer clear must not be undone by the stale failed reschedule's compensation",
            )
            assertTrue(
                fakes.scheduler.cancelledTasks.contains(TaskId("t1")),
                "clear must cancel task reminders after it acquires the mutex",
            )
            assertEquals(
                listOf(-15, -60, -15),
                fakes.scheduler.scheduled.map { it.offsetMinutes },
                "the clear adds no arm call; the compensation re-arm was the last schedule",
            )
        }
}

/**
 * Drains the test dispatcher after a one-shot gate is released until [settled] is true.
 *
 * The blocked arm's resume, its `NonCancellable` compensation (restore/delete + re-arm/cancel),
 * the mutex handoff and the queued operation cross several resumptions; [runCurrent] once per
 * stage pumps them on virtual time with no real delay. The [maxPumps] bound turns a genuine
 * deadlock into a failed assertion instead of hanging; extra pumps after idle are no-ops.
 * Returns the number of pumps for diagnostic messages.
 */
private fun TestScope.pumpUntil(
    maxPumps: Int = 200,
    settled: () -> Boolean,
): Int {
    var pumps = 0
    while (pumps < maxPumps && !settled()) {
        runCurrent()
        pumps++
    }
    runCurrent()
    return pumps
}
