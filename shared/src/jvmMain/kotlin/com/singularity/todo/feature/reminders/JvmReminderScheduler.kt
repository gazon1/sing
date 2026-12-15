package com.singularity.todo.feature.reminders

import co.touchlab.kermit.Logger
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.notifications.Notifier
import com.singularity.todo.core.process.Subprocess
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock

/**
 * Desktop [ReminderScheduler] backed by one `systemd --user` transient timer per reminder.
 *
 * ## Why systemd, and why not the `at(1)` backend this class replaced
 *
 * The JVM half of the deleted `NotificationPort` shelled out to `at(1)`, and it is not to
 * be revived: `cancelAll()` ran `atq`/`atrm` across **every** `at` job on the host,
 * including jobs the user had queued outside this app, and `scheduleAt()` fell back to
 * firing immediately when `at` exited non-zero — so an 18:00 reminder fired at once on
 * any host without `atd`. See
 * `docs/decisions/2026-10-06-notification-port-deleted-because-it-cancelled-other-peoples-jobs.md`.
 *
 * `systemd --user` fixes both halves of that. A unit is named, so cancelling is
 * `systemctl --user stop <unit>` against a name this app chose — there is no enumeration
 * step that can touch anything else. And a failed `systemd-run` is reported here as a
 * failure, never papered over with an immediate fire.
 *
 * ## The unit is this app's own launcher
 *
 * `systemd-run` cannot reach the database, and the notification text has to be computed
 * from a fresh read of the task title at fire time (see [ReminderDelivery]). So the unit
 * runs `singularity-todo fire-reminder <id> <userId>` — the packaged launcher, which
 * returns from `main` before touching AWT — rather than a second helper binary. A helper
 * binary would be a reminder that silently does not fire wherever it was not installed.
 *
 * ## What this does *not* survive: logout
 *
 * A transient unit is created in the user manager and **dies with it**. Reboot, logout, or
 * `systemctl --user daemon-reload` all leave the reminder rows in the database with no
 * unit behind them. That is why the desktop entry point re-arms future reminders at launch.
 * It is **not** the same as Android's `BOOT_COMPLETED` catch-up: `JvmReminderRearm` skips
 * reminders whose `fireAt` has already passed, so a reminder missed while the user manager
 * was gone is not replayed automatically. This is a real gap against
 * `AlarmManager.setAlarmClock`, which survives all three, and it is stated here rather than
 * discovered later by a user whose 18:00 reminder did not arrive after they rebooted.
 *
 * ## Why `DBUS_SESSION_BUS_ADDRESS` is set explicitly
 *
 * `notify-send` needs the session bus, and a `systemd --user` unit does not inherit one:
 * the user manager's environment is not the graphical session's. Without this the unit
 * runs, succeeds, and displays nothing — the worst possible outcome, because every exit
 * code says the reminder fired. The bus socket is derived from `XDG_RUNTIME_DIR`, which
 * is where it lives by specification.
 */
class JvmReminderScheduler(
    private val clock: Clock,
    private val reminderRepo: ReminderRepository,
    private val notifier: Notifier,
    private val sessionBusAddress: String? = defaultSessionBusAddress(),
    private val launcherPath: String = REMINDER_LAUNCHER_PATH,
    /**
     * The dispatcher the blocking subprocess runner executes on. Injected (as in
     * `JvmNotifier`) so production runs host commands on the blocking IO pool while tests
     * supply their own runner and stay on the test dispatcher.
     */
    private val ioContext: CoroutineContext = Dispatchers.IO,
    private val runCommand: suspend (List<String>) -> Int = { argv ->
        withContext(ioContext) { Subprocess.runQuietly(argv, SUBPROCESS_TIMEOUT_MS) }
    },
    private val userSystemdAvailable: () -> Boolean = ::probeUserSystemd,
) : ReminderScheduler {
    /**
     * Whether this host can actually arm a reminder that will be seen.
     *
     * A **conjunction**, and deliberately so: arming a timer on a host that cannot
     * display a notification produces a reminder that fires invisibly, which is the same
     * class of defect as a reminder that never fires. The two capabilities are checked
     * once, here, so no caller has to know that Desktop's reminder support needs both.
     */
    private val armable: Boolean by lazy { userSystemdAvailable() && notifier.isSupported }

    override val isSupported: Boolean get() = armable

    /**
     * Serializes this singleton's unit-mutating subprocess sequences (arm/re-arm and cancel).
     *
     * The slot's `reminderMutationMutex` only guards the slot's own writes; it does not cover
     * concurrent callers of this Koin singleton — `JvmReminderRearm.run()`, the slot,
     * `GoogleTaskApplier`, cancel and boot/data-changed catch-up. Without this lock two arms (or
     * an arm and a cancel) for the same unit could interleave stop/create/stop and leave a stale
     * timer or cancel a timer that was just created. This is one scheduler-owned instance field:
     * no global or file-level mutable state, no keyed-lock registry, no per-call scheduler.
     *
     * Non-reentrant: [cancelByTask] enumerates without this lock and then calls the public
     * [cancel], which acquires and releases it per id. Do NOT wrap [cancelByTask]'s enumeration and
     * `forEach` in `withLock` — kotlinx `Mutex` is not reentrant, and the nested [cancel] would
     * deadlock. Waiting on the lock is cancellable (`withLock`), so a waiting coroutine's
     * CancellationException propagates; the wait is never wrapped in `NonCancellable`.
     */
    private val unitMutationMutex = Mutex()

    override suspend fun schedule(reminder: Reminder) {
        if (!armable) throw RemindersUnsupportedException("schedule a reminder")
        // The whole arming sequence — past-due stop/refuse, the reschedule stop, the post-stop
        // re-check and the create — is one critical section for this unit.
        unitMutationMutex.withLock { scheduleUnitMutation(reminder) }
    }

    /**
     * The unit-mutating body of [schedule], run while [unitMutationMutex] is held. Only the public
     * [schedule] wrapper calls this, inside `withLock`; the private stop/refuse helpers it invokes
     * do not acquire the mutex themselves, so there is no re-entrant lock acquisition.
     */
    private suspend fun scheduleUnitMutation(reminder: Reminder) {
        val unit = unitName(reminder.userId, reminder.id)
        val now = clock.now().toEpochMilliseconds()
        if (reminder.fireAt <= now) refusePastDueArm(unit, reminder, now)

        // Replacing an existing timer must drop the old unit first: systemd-run refuses
        // to create a transient unit whose name is already taken. The same reminder id is
        // reused when the user changes the offset (same id, new fireAt), and a re-arm can
        // meet a leftover unit from a previous run that did not exit cleanly. Stopping a
        // unit that does not exist is harmless; we ignore the exit code.
        stopUnitOrThrow(unit)

        // The stop sequence above runs several bounded subprocess calls (stop timer/service, and
        // on a non-zero stop the is-active probes), each up to SUBPROCESS_TIMEOUT_MS. A reminder
        // that was future on entry can cross its fireAt while those run. Re-check the clock AFTER
        // the old unit is confirmed stopped but BEFORE building/running systemd-run: arming
        // `--on-calendar=@<past>` would create a timer for a moment that has already gone, a
        // silent mis-arm. The stale unit is already stopped, so refuse without creating a timer.
        // The slot's schedule-failure compensation rolls the saved row back (delete a new row, or
        // restore and re-arm the previous reminder); the scheduler never posts a notification.
        val afterStopNow = clock.now().toEpochMilliseconds()
        if (reminder.fireAt <= afterStopNow) {
            throw ReminderNotArmedException(
                "Reminder ${reminder.id.value} was NOT scheduled: its fire time " +
                    "${reminder.fireAt} passed while the previous unit '$unit' was being stopped " +
                    "(now=$afterStopNow). The old unit was stopped and no new timer was created; " +
                    "the saved reminder row must be rolled back.",
            )
        }

        // `@<epoch-seconds>`: systemd resolves this against the **realtime** clock, so a
        // machine that suspends wakes up and still fires at the wall-clock time the user
        // chose. A relative `--on-active` timer would count monotonic time and fire late.
        // Second precision is what systemd's calendar syntax offers, and a reminder that
        // is up to a second early is not a defect anyone can perceive.
        val argv =
            buildList {
                add("systemd-run")
                add("--user")
                add("--unit=$unit")
                add("--on-calendar=@${reminder.fireAt / MILLIS_PER_SECOND}")
                // systemd coalesces timers by default; a reminder is not a poll.
                add("--timer-property=AccuracySec=1s")
                sessionBusAddress?.let { add("--setenv=DBUS_SESSION_BUS_ADDRESS=$it") }
                add("--")
                add(launcherPath)
                add(JvmReminderFireCommand.COMMAND)
                add(reminder.id.value)
                add(reminder.userId.value)
            }

        val exit = runCommand(argv)
        if (exit != 0) {
            // Thrown, not logged. The caller is about to tell the user the reminder is set;
            // a timer that was never created is a lie told to the person relying on it.
            throw IllegalStateException(
                "systemd-run exited $exit arming unit '$unit'. The reminder was NOT " +
                    "scheduled. Check that a systemd user session is available " +
                    "(`systemctl --user is-system-running`).",
            )
        }
        logger.d { "Armed systemd unit $unit for reminder ${reminder.id.value}" }
    }

    /**
     * Stop any stale same-name unit for a past-due arm, create no timer, and refuse explicitly.
     *
     * Returns [Nothing] because it always throws: a raced/rescheduled reminder whose time has
     * already passed must not be a silent success. Extracted from [schedule] so the arming
     * function's throw count stays focused on the unsupported and `systemd-run` failure paths
     * while this cleanup-plus-refusal owns the past-due branch.
     */
    private suspend fun refusePastDueArm(
        unit: String,
        reminder: Reminder,
        now: Long,
    ): Nothing {
        // Replacing an armed future reminder with a past-due time must still remove the previously
        // scheduled unit; leaving it behind would fire a reminder the user no longer asked for.
        // No new timer is created, and the throw lets the slot roll the saved row back (delete a
        // new reminder, or restore/re-arm the previous future one) instead of leaving a
        // false-active row with no alarm.
        stopUnitOrThrow(unit)
        logger.d { "Reminder ${reminder.id.value} is already due; removed stale unit and refusing to arm a past time" }
        throw ReminderNotArmedException(
            "Reminder ${reminder.id.value} was NOT scheduled: its fire time " +
                "${reminder.fireAt} is at or before the current time $now. The stale unit was " +
                "stopped and no new timer was created; the saved reminder row must be rolled back.",
        )
    }

    /**
     * Stop the timer and its service.
     *
     * Stays silent when the unit does not exist, and — unlike [schedule] — that silence
     * is correct rather than a swallowed failure: the state being asked for ("not armed")
     * is already true. Throwing here would break every cleanup path that runs on task
     * deletion, and would leave rows written by a build where the unit had already been
     * reaped by systemd impossible to tidy up.
     */
    override suspend fun cancel(
        id: ReminderId,
        userId: UserId,
    ) {
        if (!armable) return
        // Same lock as schedule: an arm and a cancel for one unit must not interleave their
        // stop/create calls. Idempotent for a missing unit (stopUnit ignores exit codes).
        unitMutationMutex.withLock {
            stopUnit(unitName(userId, id))
        }
    }

    /**
     * Stops the timer and its service. Ignores exit codes: a missing unit is already
     * stopped, and a stop failure must not block cleanup paths.
     */
    private suspend fun stopUnit(unit: String) {
        runCommand(listOf("systemctl", "--user", "stop", "$unit.timer"))
        // The service may already be running even after its timer is stopped — a stop of
        // the timer alone would let a due reminder fire after the user cancelled it.
        runCommand(listOf("systemctl", "--user", "stop", "$unit.service"))
    }

    /**
     * Stops the timer and its service before arming a replacement.
     *
     * A non-zero exit is not always fatal (`stop` can fail for a missing unit), so we
     * only fail closed when the old unit still appears active after the stop attempt.
     * This preserves safe re-cancel of missing units while preventing a false-positive
     * "rescheduled" result when systemd refused to stop a still-present old unit.
     */
    private suspend fun stopUnitOrThrow(unit: String) {
        val timerExit = runCommand(listOf("systemctl", "--user", "stop", "$unit.timer"))
        val serviceExit = runCommand(listOf("systemctl", "--user", "stop", "$unit.service"))
        if (timerExit == 0 && serviceExit == 0) return

        // A non-zero stop is normal for a unit that was already reaped: systemd exits 5
        // ("unit not loaded"). `is-active` distinguishes that confirmed absence from a
        // manager/query failure. A reachable manager answers 0 (active), 3 (inactive) or
        // 4 (no such unit); 1 means the manager/transport failed and -1 is our timeout or
        // interrupt sentinel. Treating 1/-1 as "inactive" would fail open and arm a replacement
        // while the old unit may still be live, so those states fail closed below.
        val timerIsActiveExit = runCommand(listOf("systemctl", "--user", "is-active", "$unit.timer"))
        val serviceIsActiveExit = runCommand(listOf("systemctl", "--user", "is-active", "$unit.service"))

        val timerActive = timerIsActiveExit == 0
        val serviceActive = serviceIsActiveExit == 0
        if (timerActive || serviceActive) {
            error(
                "systemctl stop failed for '$unit' (timerExit=$timerExit, serviceExit=$serviceExit, " +
                    "timerActive=$timerActive, serviceActive=$serviceActive). The reminder was NOT " +
                    "rescheduled because the old unit may still be armed.",
            )
        }

        val timerConfirmedStopped =
            timerIsActiveExit == IS_ACTIVE_INACTIVE_EXIT ||
                timerIsActiveExit == IS_ACTIVE_NO_SUCH_UNIT_EXIT
        val serviceConfirmedStopped =
            serviceIsActiveExit == IS_ACTIVE_INACTIVE_EXIT ||
                serviceIsActiveExit == IS_ACTIVE_NO_SUCH_UNIT_EXIT
        if (!timerConfirmedStopped || !serviceConfirmedStopped) {
            // The manager is unreachable or the query itself failed, so the old unit's state is
            // unknown. Do not create the replacement: that could leave two timers or resurrect a
            // unit the user cancelled. The exit codes are the only diagnostics available here.
            error(
                "systemctl stop failed for '$unit' and its stopped state could not be confirmed " +
                    "(timerExit=$timerExit, serviceExit=$serviceExit, " +
                    "timerIsActiveExit=$timerIsActiveExit, serviceIsActiveExit=$serviceIsActiveExit). " +
                    "The reminder was NOT rescheduled because the systemd user manager may be " +
                    "unreachable and the old unit may still be armed.",
            )
        }
    }

    /**
     * Enumerates via the repository WITHOUT the scheduler lock, then cancels each unit through the
     * public locking [cancel]. Same shape as Android.
     *
     * No outer `withLock` here: kotlinx `Mutex` is not reentrant, and the per-id [cancel] below
     * acquires [unitMutationMutex] itself. Holding the lock around the enumeration + `forEach`
     * would make that nested [cancel] deadlock. Each id's cancel is independently serialized; the
     * UserId filter keeps another profile's reminders untouched.
     */
    override suspend fun cancelByTask(
        taskId: TaskId,
        userId: UserId,
    ) {
        if (!armable) return
        reminderRepo
            .watchByTask(taskId)
            .first()
            .filter { it.userId == userId }
            .forEach { cancel(it.id, it.userId) }
    }

    internal companion object {
        val logger = Logger.withTag("JvmReminderScheduler")

        const val SYSTEMD_RUN = "systemd-run"
        const val SYSTEMCTL = "systemctl"

        /** `systemctl is-active` exit code: the unit is loaded but not active. */
        const val IS_ACTIVE_INACTIVE_EXIT = 3

        /** `systemctl is-active` exit code: the manager answered and there is no such unit. */
        const val IS_ACTIVE_NO_SUCH_UNIT_EXIT = 4

        const val MILLIS_PER_SECOND = 1000L

        /** Upper bound for one host subprocess: a capability probe or a systemctl/systemd-run call. */
        const val SUBPROCESS_TIMEOUT_MS = 10_000L

        /**
         * The session bus socket, or null when the host does not advertise one.
         *
         * Null rather than a guess: a wrong address is worse than no address, because
         * `notify-send` will fail to connect and the unit will exit non-zero on a host that
         * could have displayed the notification.
         */
        fun defaultSessionBusAddress(): String? =
            System.getenv("XDG_RUNTIME_DIR")?.takeIf { it.isNotBlank() }?.let { "unix:path=$it/bus" }

        /**
         * Whether a `systemd --user` manager is actually reachable on this host.
         *
         * `systemd-run --user --version` proves the binary exists but does not contact the
         * user manager. `systemctl --user show-environment` is a read-only request that does
         * contact the manager, so it distinguishes "binary installed" from "user session
         * unavailable" (container/SSH session without a user manager).
         */
        internal fun probeUserSystemd(
            runCommand: (List<String>) -> Int = { Subprocess.runQuietly(it, SUBPROCESS_TIMEOUT_MS) },
        ): Boolean =
            runCommand(listOf(SYSTEMD_RUN, "--user", "--version")) == 0 &&
                runCommand(listOf(SYSTEMCTL, "--user", "show-environment")) == 0
    }
}

/**
 * Where a `systemd --user` reminder unit finds the launcher.
 *
 * ## This path was wrong until 2026-10-16
 *
 * It used to be `/usr/bin/singularity-todo`, on the belief — stated here, and asserted by
 * `JvmReminderSchedulerLauncherPathTest` — that "jpackage puts a Deb's launcher on `PATH`
 * under its `packageName`". It does not. Read out of a published package:
 *
 * ```
 * $ dpkg-deb -c singularity-0.2.1-rc.1-linux-x64.deb | grep bin/singularity
 * -rwxr-xr-x root/root 17688 ./opt/singularity-todo/bin/singularity-todo
 * $ rpm -qlp singularity-0.2.1-rc.1-linux-x64.rpm | grep bin/singularity
 * /opt/singularity-todo/bin/singularity-todo
 * ```
 *
 * No `/usr/bin/singularity-todo` is installed and no symlink is created, by either
 * format. Every reminder unit therefore failed to start with `systemd-run` exiting
 * non-zero — the one case where the failure *is* loud, because `schedule` throws, but
 * only for users who had already installed a package and set a reminder.
 *
 * ## Why the old test did not catch it
 *
 * It compared this constant against `packageName` read from `desktopApp/build.gradle.kts`
 * and derived `/usr/bin/<packageName>` itself — a constant compared with a constant. Both
 * halves came from the same false belief, so the agreement was evidence of nothing. A test
 * that certifies the wrong premise is worse than no test, because it reads as coverage.
 * The expectation is now the path jpackage actually installs, and the release pipeline
 * installs the package and runs the launcher before anything is published (#664), so the
 * claim is checked against a real `.deb`/`.rpm` rather than against this file's opinion.
 *
 * ## Why it is still a constant and not a lookup
 *
 * `which singularity-todo` would tolerate a rename by finding whatever is installed — and
 * would also find a *different* binary if the name were ever taken. The point of the
 * constant is that the unit runs **this** app and nothing else, which is the containment
 * property that outlived the deleted `at` backend.
 */
internal const val REMINDER_LAUNCHER_PATH = "/opt/singularity-todo/bin/singularity-todo"

/**
 * The systemd unit name for one reminder.
 *
 * Namespaced under `singularity-reminder-` so that every unit this app can stop is one
 * whose name begins with that prefix. That is the whole containment property: cancellation
 * is a targeted `stop` on a name we chose, never an enumeration of the user's units.
 *
 * Sanitised because the parts are value classes over strings and a unit name is parsed by
 * systemd, not passed as an opaque token. A `-` substitution is unambiguous here — the
 * separator is also `-`, and the two id components have fixed lengths in practice.
 */
internal fun unitName(
    userId: UserId,
    id: ReminderId,
): String = "singularity-reminder-${sanitize(userId.value)}-${sanitize(id.value)}"

private fun sanitize(raw: String): String =
    buildString(raw.length) {
        raw.take(MAX_ID_COMPONENT).forEach { c ->
            append(if (c.isLetterOrDigit() || c == '-' || c == '_') c else '-')
        }
    }

/** systemd caps a unit name at 255 bytes; the prefix and two components stay well inside it. */
private const val MAX_ID_COMPONENT = 64
