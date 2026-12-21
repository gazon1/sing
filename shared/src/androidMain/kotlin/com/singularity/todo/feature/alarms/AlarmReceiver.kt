package com.singularity.todo.feature.alarms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import co.touchlab.kermit.Logger
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.feature.alarms.AlarmContract.EXTRA_PHASE
import com.singularity.todo.feature.alarms.AlarmContract.EXTRA_REMINDER_FIRE_AT
import com.singularity.todo.feature.alarms.AlarmContract.EXTRA_REMINDER_ID
import com.singularity.todo.feature.alarms.AlarmContract.EXTRA_USER_ID
import com.singularity.todo.feature.pomodoro.PomodoroPhase
import com.singularity.todo.feature.reminders.AlarmHandler
import com.singularity.todo.feature.reminders.ReminderId
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.context.GlobalContext

/**
 * Multi-action [BroadcastReceiver] that handles all alarm-driven events:
 *
 * - [ACTION_REMINDER_FIRE]        — reminder due; reads fresh task title from DB and posts notification
 * - [ACTION_POMODORO_PHASE_END]   — pomodoro phase ended; posts "work ended" / "back to work" notification
 * - [ACTION_BOOT_COMPLETED]       — device rebooted; catch-up past-due reminders + re-schedule all
 * - [ACTION_REMINDER_DATA_CHANGED] — reminder list changed; re-schedule all active reminders
 *
 * Uses [goAsync] + a dedicated [CoroutineScope] for clean lifecycle management.
 * All heavy work (DB reads, notification posting) runs on [Dispatchers.IO].
 *
 * ## Stale-text fix
 * Notification title/body are computed at fire time by reading the fresh task title from Room DB.
 * This avoids showing stale titles when the user renamed a task after scheduling the reminder.
 *
 * ## Multi-profile
 * All alarm keys include `userId` to prevent cross-profile collisions:
 * `"reminder:${userId.value}:${reminderId.value}"`
 */
class AlarmReceiver :
    BroadcastReceiver(),
    KoinComponent {
    private val log = Logger.withTag("AlarmReceiver")

    private val handler: AlarmHandler by inject()
    private val crashReporter: CrashReportingPort by inject()

    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        // Defensive: ensure Koin is initialized before injecting dependencies.
        // On some Android versions the BroadcastReceiver can fire before Application.onCreate.
        if (GlobalContext.getOrNull() == null) {
            log.e { "Koin not initialized — skipping alarm handling" }
            goAsync().finish()
            return
        }
        val pendingResult = goAsync()
        val scope =
            CoroutineScope(
                Dispatchers.IO +
                    SupervisorJob() +
                    CoroutineExceptionHandler { _, e ->
                        log.e(e) { "AlarmReceiver failed" }
                        crashReporter.report(e, "alarm.receiver_failed")
                    },
            )
        scope.launch {
            try {
                when (intent.action) {
                    ACTION_REMINDER_FIRE -> handleReminderFire(intent)
                    ACTION_POMODORO_PHASE_END -> handlePomodoroPhaseEnd(intent)
                    ACTION_BOOT_COMPLETED -> enqueueCatchUp(context)
                    ACTION_REMINDER_DATA_CHANGED -> rescheduleAll()
                }
            } finally {
                pendingResult.finish()
                scope.cancel()
            }
        }
    }

    // ─── Handlers ───────────────────────────────────────────────────────────────

    private suspend fun handleReminderFire(intent: Intent) {
        val reminderId = intent.reminderIdOrNull ?: return
        val userId = intent.userIdOrNull ?: return
        // The fire moment the alarm was armed for. It is what tells the delivery that this
        // alarm belongs to a moment the row may no longer name — the reminder was re-timed
        // after the alarm was armed, and the row kept the same id.
        val fireAt = intent.fireAtOrNull
        handler.reminderFired(reminderId, userId, fireAt)
    }

    private suspend fun handlePomodoroPhaseEnd(intent: Intent) {
        val phase = intent.phaseOrNull ?: return
        handler.pomodoroPhaseEnded(phase)
    }

    /**
     * Boot and data-changed catch-up.
     *
     * The ordering — fire what was missed, then re-arm what is still ahead — lives in
     * [AlarmHandler.catchUp], where it can be tested. This class only says *that* a boot
     * happened, which is the one fact only a `BroadcastReceiver` can supply.
     */
    private suspend fun rescheduleAll() = handler.catchUp()

    /**
     * Defer the boot catch-up to WorkManager so it is not bound by the broadcast's
     * ~10s window. The receiver returns immediately.
     */
    private fun enqueueCatchUp(context: Context) {
        val request = androidx.work.OneTimeWorkRequestBuilder<ReminderCatchUpWorker>().build()
        androidx.work.WorkManager.getInstance(context).enqueueUniqueWork(
            "reminder-catchup",
            androidx.work.ExistingWorkPolicy.KEEP,
            request,
        )
    }

    // ─── Intent helpers ─────────────────────────────────────────────────────────

    private val Intent.reminderIdOrNull: ReminderId?
        get() = getStringExtra(EXTRA_REMINDER_ID)?.let(::ReminderId)

    private val Intent.userIdOrNull: com.singularity.todo.core.ids.UserId?
        get() =
            getStringExtra(EXTRA_USER_ID)?.let {
                com.singularity.todo.core.ids
                    .UserId(it)
            }

    private val Intent.phaseOrNull: PomodoroPhase?
        get() =
            getStringExtra(EXTRA_PHASE)?.let { phaseName ->
                runCatching { PomodoroPhase.valueOf(phaseName) }.getOrNull()
            }

    /**
     * The fire moment the alarm was armed for, or null when the alarm carries none.
     *
     * Null is the legacy case — an alarm armed before the moment travelled with it — and it
     * means the delivery has no expectation to check, not that the fire is wrong.
     */
    private val Intent.fireAtOrNull: Long?
        get() =
            getLongExtra(EXTRA_REMINDER_FIRE_AT, -1L)
                .takeIf { it >= 0L }

    // ─── Companion ──────────────────────────────────────────────────────────────

    companion object {
        // Android-specific action names — not shared with commonMain
        const val ACTION_REMINDER_FIRE = "com.singularity.todo.feature.alarms.ACTION_REMINDER_FIRE"
        const val ACTION_POMODORO_PHASE_END = "com.singularity.todo.feature.alarms.ACTION_POMODORO_PHASE_END"
        const val ACTION_REMINDER_DATA_CHANGED = "com.singularity.todo.feature.alarms.ACTION_REMINDER_DATA_CHANGED"
        const val ACTION_BOOT_COMPLETED = "android.intent.action.BOOT_COMPLETED"
    }
}
