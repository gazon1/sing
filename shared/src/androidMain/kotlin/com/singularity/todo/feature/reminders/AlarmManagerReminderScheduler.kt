package com.singularity.todo.feature.reminders

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.singularity.todo.feature.alarms.AlarmContract
import com.singularity.todo.feature.alarms.AlarmReceiver
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.flow.first
import kotlin.time.Clock

/**
 * Android [ReminderScheduler] implementation using [AlarmManager.setAlarmClock].
 *
 * Uses `setAlarmClock` which is:
 * - exempt from Doze App Standby
 * - exempt from `SCHEDULE_EXACT_ALARM` permission checks (no `<uses-permission>` needed)
 * - guaranteed to fire even if the device is in deep sleep
 *
 * ## Alarm key format
 * All alarms are keyed by `"reminder:${userId.value}:${id.value}"` to ensure
 * cross-profile isolation.
 *
 * ## Stale-text fix
 * The notification title/body are **not** passed via PendingIntent extras.
 * Instead, [AlarmReceiver.handleReminderFire] reads the fresh task title from Room DB
 * at fire time. This prevents showing stale task names when the user renamed a task
 * after scheduling the reminder.
 *
 * @param context Android [Context] (application or activity scoped).
 * @param clock Injected [Clock] for testability.
 * @param reminderRepo [ReminderRepository] — used by [cancelByTask] to enumerate all reminders for a task.
 */
class AlarmManagerReminderScheduler(
    private val context: Context,
    private val clock: Clock,
    private val reminderRepo: ReminderRepository,
) : ReminderScheduler {
    private val alarmManager: AlarmManager =
        context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    /** AlarmManager is the platform alarm authority; there is no fallback here. */
    override val isSupported: Boolean = true

    override suspend fun schedule(reminder: Reminder) {
        // A past-due reminder has no future alarm to set, and AlarmManager would not fire it
        // immediately anyway. Refuse explicitly instead of returning normally: a silent return
        // makes the caller believe the alarm was armed and leaves a false-active row. The slot
        // catches this and rolls the row back; boot/data-changed re-arm filters future rows and
        // narrow-catches a raced refusal. Future times keep the exact setAlarmClock path below,
        // so Doze/boot/PendingIntent guarantees are unchanged.
        if (reminder.fireAt <= clock.now().toEpochMilliseconds()) {
            throw ReminderNotArmedException(
                "Reminder ${reminder.id.value} was NOT scheduled on Android: its fire time " +
                    "${reminder.fireAt} is at or before now; no past or present alarm is fired. " +
                    "The caller rolls back the saved row or skips this raced re-arm.",
            )
        }
        alarmManager.setAlarmClock(
            AlarmManager.AlarmClockInfo(reminder.fireAt, null),
            buildPending(reminder),
        )
    }

    /**
     * Cancels the alarm, and confirms it.
     *
     * `AlarmManager.cancel` is a local, synchronous call into the platform: it either
     * removes the alarm or there is nothing to remove. There is no third answer here, so
     * the outcome is always [ReminderCancelOutcome.Cancelled] — unlike the Desktop
     * backend, which asks a user manager that may not be answering.
     */
    override suspend fun cancel(
        id: ReminderId,
        userId: com.singularity.todo.core.ids.UserId,
    ): ReminderCancelOutcome {
        alarmManager.cancel(buildPending(id, userId, includeExtras = false))
        return ReminderCancelOutcome.Cancelled
    }

    override suspend fun cancelByTask(
        taskId: TaskId,
        userId: com.singularity.todo.core.ids.UserId,
    ): ReminderCancelOutcome {
        reminderRepo
            .watchByTask(taskId)
            .first()
            .filter { it.userId == userId }
            .forEach { cancel(it.id, it.userId) }
        return ReminderCancelOutcome.Cancelled
    }

    // ─── PendingIntent builders ─────────────────────────────────────────────────

    private fun buildPending(reminder: Reminder): PendingIntent =
        buildPending(reminder.id, reminder.userId, includeExtras = true)

    private fun buildPending(
        id: ReminderId,
        userId: com.singularity.todo.core.ids.UserId,
        includeExtras: Boolean,
    ): PendingIntent {
        val intent =
            Intent(context, AlarmReceiver::class.java).apply {
                action = AlarmReceiver.ACTION_REMINDER_FIRE
                // Data URI makes each reminder's PendingIntent unique even when the
                // 32-bit request code (hashCode) collides, so a collision can no
                // longer overwrite another reminder's alarm.
                data = android.net.Uri.parse("reminder:${userId.value}:${id.value}")
                if (includeExtras) {
                    putExtra(AlarmContract.EXTRA_REMINDER_ID, id.value)
                    putExtra(AlarmContract.EXTRA_USER_ID, userId.value)
                }
            }
        return PendingIntent.getBroadcast(
            context,
            AlarmContract.tagFor(userId, id).hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
