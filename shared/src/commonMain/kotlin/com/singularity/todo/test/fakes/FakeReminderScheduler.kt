package com.singularity.todo.test.fakes

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderCancelOutcome
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderScheduler
import com.singularity.todo.feature.tasks.domain.model.TaskId

/**
 * A [ReminderScheduler] that records instead of arming anything.
 *
 * ## Why recording matters more than the return value
 *
 * Every other fake here answers "did the write happen?" by storing the row. That is not
 * enough for the scheduler, because writing a reminder's new `fireAt` and *arming the alarm*
 * are two separate acts and only one of them is observable in the database. A fake that
 * merely accepted the upsert would let a regression that stops rescheduling pass every test
 * that only inspects the table — which is exactly the shape of bug it exists to catch.
 *
 * So `scheduled` and `cancelled` are the assertions. A test that wants to know whether a
 * reminder actually re-armed can ask; one that only cares about the row can ignore them.
 *
 * Deliberately capable of failing: [failOnSchedule] makes the scheduler throw, so the call
 * path that has to cope with an alarm it could not arm is reachable without a real OS, and
 * [refuseFirstReplacementArm] refuses the replacement alone, so the path that has to cope
 * with a *first* arming that worked and a replacement that did not is reachable too.
 *
 * ## The fake keeps the alarm when the cancellation is unconfirmed
 *
 * [ReminderCancelOutcome.Unconfirmed] says the platform could not confirm that the alarm
 * is gone. A fake that removed it anyway would make every caller of the outcome look
 * correct while testing nothing: the state the outcome exists to report — *the alarm may
 * still be armed* — would never exist in the fake, so no test could catch a caller that
 * assumed the alarm was gone.
 *
 * [isSupported] defaults to `true` so existing tests keep exercising the write path;
 * pass `supported = false` to reproduce a platform with no alarm scheduler.
 */
open class FakeReminderScheduler(
    /** When true, [schedule] throws. Used to exercise the "moved but could not re-arm" path. */
    private val failOnSchedule: Boolean = false,
    /**
     * What a cancellation reports.
     *
     * Defaults to the confirmed outcome. [ReminderCancelOutcome.Unconfirmed] reproduces the
     * Desktop backend's honest answer on a host whose systemd manager stopped answering —
     * the case where the alarm may still be armed and the caller has to decide what that
     * means for the row it is about to delete.
     */
    private val cancelOutcome: ReminderCancelOutcome = ReminderCancelOutcome.Cancelled,
    /**
     * When true, the **first replacement** arming of a reminder is refused.
     *
     * The initial arming succeeds; the next attempt to arm the same reminder fails; a
     * later attempt succeeds again. That is the shape a real refusal has: the platform
     * armed the reminder once and then declined the replacement, and a later attempt is
     * not permanently doomed. [failOnSchedule] refuses *every* arming, which models a
     * platform with no scheduler at all — a different failure, and one that cannot tell
     * "the replacement was refused" apart from "nothing was ever armed".
     */
    private val refuseFirstReplacementArm: Boolean = false,
    override val isSupported: Boolean = true,
) : ReminderScheduler {
    /** Every alarm this scheduler has been asked to arm, in order. */
    val scheduled = mutableListOf<Reminder>()

    /** Every alarm this scheduler has been asked to drop, in order. */
    val cancelled = mutableListOf<ReminderId>()

    /** Reminders currently believed armed, keyed the way the real scheduler keys them. */
    private val armed = linkedMapOf<String, Reminder>()

    /** How many times each alarm key was armed — the second arm is a replacement. */
    private val armCounts = mutableMapOf<String, Int>()

    override suspend fun schedule(reminder: Reminder) {
        if (failOnSchedule) throw IllegalStateException("alarm could not be armed (test)")
        val key = armKey(reminder.id, reminder.userId)
        val arms = (armCounts[key] ?: 0) + 1
        armCounts[key] = arms
        if (refuseFirstReplacementArm && arms == 2) {
            throw IllegalStateException(
                "the replacement alarm for ${reminder.id.value} was refused (test)",
            )
        }
        scheduled += reminder
        armed[key] = reminder
    }

    override suspend fun cancel(
        id: ReminderId,
        userId: UserId,
    ): ReminderCancelOutcome {
        cancelled += id
        // The alarm is only known to be gone when the platform said so. An unconfirmed
        // cancellation means the alarm may still be armed, and a fake that dropped it
        // anyway would assert the opposite of what the outcome reports — the alarm and
        // the row would agree in the fake and disagree in production.
        if (cancelOutcome is ReminderCancelOutcome.Cancelled) {
            armed.remove(armKey(id, userId))
        }
        return cancelOutcome
    }

    override suspend fun cancelByTask(
        taskId: TaskId,
        userId: UserId,
    ): ReminderCancelOutcome {
        cancelled +=
            armed.values
                .filter { it.taskId == taskId && it.userId == userId }
                .map { it.id }
        // Same rule as [cancel]: only a confirmed outcome removes the alarm.
        if (cancelOutcome is ReminderCancelOutcome.Cancelled) {
            armed.entries.removeAll { it.value.taskId == taskId && it.value.userId == userId }
        }
        return cancelOutcome
    }

    /** The alarm believed armed for [id], or null. The question the table cannot answer. */
    fun armedFor(
        id: ReminderId,
        userId: UserId,
    ): Reminder? = armed[armKey(id, userId)]

    private fun armKey(
        id: ReminderId,
        userId: UserId,
    ) = "reminder:${userId.value}:${id.value}"
}
