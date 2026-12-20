package com.singularity.todo.feature.reminders

import co.touchlab.kermit.Logger
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.notifications.DBUS_SESSION_BUS_ADDRESS_ENV
import com.singularity.todo.core.notifications.Notifier
import com.singularity.todo.core.notifications.XDG_RUNTIME_DIR_ENV
import com.singularity.todo.core.process.Subprocess
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
 * is where it lives by specification, and an explicitly advertised
 * `DBUS_SESSION_BUS_ADDRESS` wins over it — the same address the notifier's probe
 * validated, so the unit is handed the bus the app itself believes in.
 *
 * ## What a cancellation reports, and what it refuses to report
 *
 * Cancelling asks the user manager to stop a unit and then asks whether it really is
 * stopped. The two questions have different answers: a **missing** unit is already
 * stopped (an idempotent success), a **refused** stop leaves the unit armed, and an
 * **unreachable** manager leaves everything unknown. Only the first two are a confirmed
 * cancellation; the third is reported as [ReminderCancelOutcome.Unconfirmed] rather than
 * as a success, and it is never raised as an exception — a cancellation that throws makes
 * every cleanup path fail, and a cleanup that always fails makes the operation it cleans
 * up after impossible. The full policy is written on [cancel].
 */
class JvmReminderScheduler(
    private val clock: Clock,
    private val reminderRepo: ReminderRepository,
    private val notifier: Notifier,
    private val sessionBusAddress: String? = defaultSessionBusAddress(),
    private val launcherPath: String = REMINDER_LAUNCHER_PATH,
    /**
     * The runner for the host commands whose **exit code** is the answer.
     *
     * Injected (as in `JvmNotifier`) so production runs host commands on the blocking IO
     * pool while tests supply their own runner and stay on the test dispatcher.
     */
    private val runCommand: suspend (List<String>) -> Int = { argv ->
        withContext(Dispatchers.IO) { Subprocess.runQuietly(argv, SUBPROCESS_TIMEOUT_MS) }
    },
    /**
     * The runner for the commands whose **answer** matters, not just their exit code.
     *
     * `systemctl show` answers with the unit's properties; an exit code alone cannot say
     * which moment a timer is armed for. Injected next to [runCommand] so a test can
     * script the answer without a systemd on the host.
     */
    private val runCommandCapturing: suspend (List<String>) -> Subprocess.CapturedCommand = { argv ->
        withContext(Dispatchers.IO) { Subprocess.captureOutput(argv, SUBPROCESS_TIMEOUT_MS) }
    },
    /**
     * The host facts the scheduling capability is made of.
     *
     * They have different lifetimes, so they are measured differently — see
     * [SystemdHostCapability].
     */
    private val hostCapability: SystemdHostCapability = SystemdHostCapability(),
) : ReminderArming {
    /**
     * Whether this host can arm a **timer** at all.
     *
     * The immutable half of the scheduling capability: an installed binary stays installed,
     * so this is measured once and remembered.
     */
    private val systemdAvailable: Boolean by lazy { hostCapability.installed() }

    /**
     * Whether a timer can be armed on this host, measured now.
     *
     * The immutable half is remembered; the mutable half — a user manager that answers —
     * is asked about every time, because the manager comes and goes with the login
     * session.
     *
     * The mutable probe is a subprocess (`systemctl --user show-environment`), so this is
     * not free: it is paid once per capability read, and a capability read happens where
     * the platform is about to act — arming a timer, cancelling a unit — not on a hot
     * path. The half that would be wasteful to re-measure (the installed binary) is the
     * half that is remembered.
     *
     * It is read separately from the delivery capability because the two fail
     * independently, and a cancellation must not be refused just because notifications
     * stopped working: a unit that was armed while the notifier was healthy has to be
     * stoppable after the notifier goes away, or the alarm outlives the reminder it was
     * armed for.
     */
    private val schedulingAvailable: Boolean
        get() = systemdAvailable && hostCapability.managerReachable()

    /**
     * Whether this host can actually arm a reminder that will be seen.
     *
     * A **conjunction**, and deliberately so: arming a timer on a host that cannot
     * display a notification produces a reminder that fires invisibly, which is the same
     * class of defect as a reminder that never fires. The two capabilities are checked
     * once, here, so no caller has to know that Desktop's reminder support needs both.
     *
     * The delivery half is [Notifier.isSupported], which says a notification *can be
     * attempted* on this host — not that one will appear. See [JvmNotifier] for the
     * honest limits of that claim and for what happens when the attempt fails.
     */
    private val armable: Boolean
        get() = schedulingAvailable && notifier.isSupported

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
     * Makes sure an alarm for [reminder] is armed, without destroying one that already is.
     *
     * ## The difference from [schedule]
     *
     * [schedule] is a **replacement**: the caller means "this reminder is now at this
     * moment", so the old unit has to go before a new one can take its name. That is right
     * for an edit and wrong for the launch-time re-arm, which runs over reminders that are
     * usually already armed and working: a replacement destroys a working timer whenever
     * the creation of its successor fails, and the reminder is then left in the database
     * with no alarm behind it.
     *
     * So this asks the alarm store what is armed before it touches anything.
     *
     * ## What it reads, and why the name is not enough
     *
     * The unit name says which reminder a unit belongs to and nothing about which moment
     * it is armed for: the name is reused when the reminder is re-timed, because the id is
     * the same. The moment is read from the unit's own command line instead — the service
     * the timer triggers runs `fire-reminder <reminderId> <userId> <fireAt>`, and that argv
     * says both whose reminder the unit is and which moment it was armed for. A unit whose
     * command line does not name this reminder and this moment is a unit for something
     * else, and it is replaced rather than trusted.
     *
     * ## What it refuses to assume
     *
     * An unreachable manager is not an absent unit. When the probe answers with anything
     * but active, inactive or no-such-unit, the state of the unit is unknown — and this
     * throws without stopping or creating anything. An unknown state must not turn into a
     * destructive guess.
     *
     * And an inactive timer is not an absent **delivery**: the service of the same unit
     * may be running the delivery right now (see [classifyReplaceableUnit]). A re-arm that
     * stopped it would kill a notification on its way out, so a running service is left
     * alone and the arm fails with a report of the state it found.
     *
     * The same care shapes the order of the operations that replace a unit: the timer is
     * stopped first, and the service is looked at afterwards, because the timer is the
     * only thing that starts the service. See [stopTimerAndConfirmNoDelivery].
     */
    override suspend fun ensureArmed(reminder: Reminder): ReminderArming.Outcome {
        if (!armable) throw RemindersUnsupportedException("arm a reminder")
        // The same lock as schedule: an arm and a cancel for one unit must not interleave
        // their stop/create calls.
        return unitMutationMutex.withLock { ensureArmedUnitMutation(reminder) }
    }

    /**
     * The unit-mutating body of [ensureArmed], run while [unitMutationMutex] is held.
     */
    private suspend fun ensureArmedUnitMutation(reminder: Reminder): ReminderArming.Outcome {
        val unit = unitName(reminder.userId, reminder.id)
        when (val existing = inspectArmedUnit(unit, reminder)) {
            is ExistingUnit.ArmedForThisMoment -> {
                logger.d {
                    "Unit $unit is already armed for reminder ${reminder.id.value} at ${reminder.fireAt}"
                }
                return ReminderArming.Outcome.AlreadyArmed
            }

            is ExistingUnit.Unknown -> {
                error(
                    "The state of unit '$unit' could not be established (${existing.reason}). " +
                        "The reminder was NOT re-armed: an unknown state is not an absent " +
                        "unit, and no unit was stopped or created.",
                )
            }

            is ExistingUnit.DeliveryRunning -> {
                // The timer is gone but the service is still running: a delivery of this
                // reminder is in flight — it may be waiting for the cross-process lock,
                // or it may be showing the notification right now. Stopping it would kill
                // a delivery in progress, and the reminder would be left in the database
                // with no alarm and no notification. The re-arm gives up on this reminder
                // and leaves the running delivery alone; it does not wait for the service
                // to finish, because the delivery may be waiting for the very lock this
                // call holds.
                error(
                    "The delivery of unit '$unit' is still running (${existing.reason}). " +
                        "The reminder was NOT re-armed: a running delivery must not be " +
                        "stopped, and no unit was stopped or created.",
                )
            }

            is ExistingUnit.NotArmed, is ExistingUnit.Stale -> {
                // Nothing is armed, or something is armed for another moment: the unit is
                // replaced below.
            }
        }

        // A reminder whose moment has passed is not armed, and nothing is stopped either:
        // an alarm armed for this very moment may be about to fire, and the delivery — not
        // the re-arm — decides whether it is still the reminder the row names.
        val now = clock.now().toEpochMilliseconds()
        if (reminder.fireAt <= now) {
            throw ReminderNotArmedException(
                "Reminder ${reminder.id.value} was NOT armed: its fire time " +
                    "${reminder.fireAt} passed before the unit '$unit' could be checked " +
                    "(now=$now). No unit was stopped and no timer was created.",
            )
        }

        // Replacing a unit drops the old one first: systemd-run refuses to create a
        // transient unit whose name is already taken.
        //
        // The re-arm stops the **timer** first and looks at the service only afterwards:
        // the timer is the only thing that starts the service, so once the timer is
        // confirmed stopped no new delivery of this reminder can begin, and the service
        // is stopped only after it has been confirmed not to be running. The other order
        // — ask about the service, then stop the timer and the service — leaves a window
        // in which the timer fires, systemd starts the delivery, and the stop kills a
        // notification that was on its way out.
        stopTimerAndConfirmNoDelivery(unit)

        // The stop above runs several bounded subprocess calls, and a reminder that was
        // future on entry can cross its fireAt while they run. Re-check the clock AFTER the
        // old unit is confirmed stopped but BEFORE creating the replacement: arming a
        // past moment would create a timer for a time that has already gone.
        val afterStopNow = clock.now().toEpochMilliseconds()
        if (reminder.fireAt <= afterStopNow) {
            throw ReminderNotArmedException(
                "Reminder ${reminder.id.value} was NOT armed: its fire time " +
                    "${reminder.fireAt} passed while the previous unit '$unit' was being " +
                    "stopped (now=$afterStopNow). The old unit was stopped and no new timer " +
                    "was created.",
            )
        }

        armUnit(reminder)
        return ReminderArming.Outcome.Armed
    }

    /**
     * What the alarm store says about the unit of one reminder.
     *
     * The five cases are the five things that can be true, and they are not the same
     * thing: only [ArmedForThisMoment] may be left alone, only [NotArmed] and [Stale] may
     * be replaced, and [Unknown] and [DeliveryRunning] may be neither.
     */
    private sealed interface ExistingUnit {
        /** The unit is armed for exactly this reminder and this moment. */
        data object ArmedForThisMoment : ExistingUnit

        /** No alarm is armed for this reminder. */
        data object NotArmed : ExistingUnit

        /** A unit exists, but it is armed for another moment or for another reminder. */
        data class Stale(val reason: String) : ExistingUnit

        /**
         * The timer is not armed, but the service of the same unit is running: a delivery
         * of this reminder is in flight.
         *
         * This is the case a timer-only probe cannot see. A `systemd --user` timer that
         * has fired goes inactive while its service keeps running — the service is the
         * delivery, and the delivery outlives the timer by as long as it takes to show a
         * notification and take the cross-process lock. Reading that as "nothing is
         * armed" made the re-arm stop the unit, and the stop killed the delivery.
         */
        data class DeliveryRunning(val reason: String) : ExistingUnit

        /** The platform did not answer, so nothing may be assumed about the unit. */
        data class Unknown(val reason: String) : ExistingUnit
    }

    /**
     * Reads what is armed for one reminder, without changing anything.
     *
     * The probe answers first whether a timer is armed at all; only then is the unit's
     * command line read, to learn *which* moment it is armed for. Reading the command
     * line of a unit that is not armed would answer for a unit that is gone.
     *
     * ## Why the service is asked about before anything is stopped
     *
     * An inactive timer does not mean that nothing is running. `systemd` activates a
     * transient timer, the timer triggers its service, the timer goes inactive — and the
     * service, which *is* the delivery (`fire-reminder`), keeps running while it shows
     * the notification. Reading "the timer is inactive" as "there is no unit here" made
     * the re-arm stop the unit, and the stop killed a delivery that was in flight: the
     * reminder stayed in the database and no notification arrived.
     *
     * So every state in which the unit would be replaced is asked about its service
     * first:
     *
     * - the service is running: the unit is left alone and the arm fails
     *   ([DeliveryRunning]) — a running delivery is never stopped by a re-arm;
     * - the service is confirmed not running (inactive or no such unit): the unit may be
     *   replaced ([NotArmed] / [Stale]);
     * - the service's state could not be established: nothing is stopped and nothing is
     *   created ([Unknown]) — an unreadable state is not an absent unit.
     */
    private suspend fun inspectArmedUnit(
        unit: String,
        reminder: Reminder,
    ): ExistingUnit {
        val timerExit = runCommand(listOf(SYSTEMCTL, "--user", "is-active", "$unit.timer"))
        return when (timerExit) {
            0 -> {
                // The timer is armed. Which moment is it armed for? Its own command line says.
                val shown =
                    runCommandCapturing(
                        listOf(
                            SYSTEMCTL,
                            "--user",
                            "show",
                            "$unit.service",
                            "--property=ExecStart",
                            "--value",
                        ),
                    )
                if (shown.exitCode != 0) {
                    ExistingUnit.Unknown("systemctl show exited ${shown.exitCode} for '$unit.service'")
                } else if (shown.stdout.contains(armMarker(reminder))) {
                    ExistingUnit.ArmedForThisMoment
                } else {
                    classifyReplaceableUnit(
                        unit,
                        staleReason = "'$unit' is armed for another moment or another reminder",
                    )
                }
            }

            // The manager answered: the timer is not running, or it is not there. Both are
            // confirmed facts about the *timer* — but the service of the same unit may
            // still be running, so the service is asked about before the unit is called
            // absent.
            IS_ACTIVE_INACTIVE_EXIT, IS_ACTIVE_NO_SUCH_UNIT_EXIT -> {
                classifyReplaceableUnit(unit, staleReason = null)
            }

            // The manager did not answer (exit 1), or the probe itself failed (-1). The
            // state of the unit is unknown, and unknown is not absent.
            else -> {
                ExistingUnit.Unknown("systemctl is-active exited $timerExit for '$unit.timer'")
            }
        }
    }

    /**
     * Classifies a unit whose timer is not armed for this reminder, by asking about its
     * service first.
     *
     * The timer and the service are two halves of one delivery: the timer fires, the
     * service delivers. Only the service tells us whether a delivery of this reminder is
     * in flight, and an in-flight delivery is never stopped by a re-arm.
     *
     * [staleReason] is non-null when a unit exists but is armed for the wrong moment (or
     * for another reminder) — such a unit is replaced; null when there is no timer at all,
     * which is the plain [ExistingUnit.NotArmed].
     */
    private suspend fun classifyReplaceableUnit(
        unit: String,
        staleReason: String?,
    ): ExistingUnit =
        when (inspectService(unit)) {
            // The delivery of this reminder is running. It may be showing the
            // notification, or it may be waiting for the cross-process lock this call
            // holds — either way it must not be stopped, and it must not be waited for
            // while the lock is held.
            ServiceState.RUNNING -> {
                ExistingUnit.DeliveryRunning(
                    "systemctl is-active reported '$unit.service' as running",
                )
            }

            // The manager answered: the service is not running, or it is not there.
            ServiceState.STOPPED -> {
                if (staleReason != null) ExistingUnit.Stale(staleReason) else ExistingUnit.NotArmed
            }

            // The manager did not answer, or the query itself failed: the state of the
            // service is unknown, and unknown is not absent.
            ServiceState.UNKNOWN -> {
                ExistingUnit.Unknown(
                    "systemctl is-active could not establish the state of '$unit.service'",
                )
            }
        }

    /** What the manager says about the service of one unit. */
    private enum class ServiceState {
        /** The service is running: a delivery of this reminder is in flight. */
        RUNNING,

        /** The service is confirmed not running. */
        STOPPED,

        /** The manager did not answer, so nothing is known about the service. */
        UNKNOWN,
    }

    /**
     * Asks whether the service of one unit is running, without changing anything.
     *
     * Three answers, and the third is the one that matters: a state that could not be
     * established is not the same as an absent service. `systemctl is-active` answers 0
     * for a running unit, 3 for an inactive one and 4 for a unit that is not there —
     * anything else (a manager that did not answer, a unit in the middle of activating)
     * is unknown.
     */
    private suspend fun inspectService(unit: String): ServiceState {
        val exit = runCommand(listOf(SYSTEMCTL, "--user", "is-active", "$unit.service"))
        return when {
            exit == 0 -> ServiceState.RUNNING
            confirmedStopped(exit) -> ServiceState.STOPPED
            else -> ServiceState.UNKNOWN
        }
    }

    /**
     * Stops the old timer of a re-arm and makes sure that no delivery of this reminder is
     * running — without ever stopping one that is.
     *
     * ## The order, and why it is this order
     *
     * The timer is the only thing that starts the service: the timer fires, systemd
     * starts the service, and the service *is* the delivery. So the timer is stopped
     * first, and the service is asked about afterwards — at a point where systemd can no
     * longer start a delivery of this reminder on its own.
     *
     * The other order has a window that nothing else closes. The service was asked about
     * and answered "not running"; the timer then fired, systemd started the service, and
     * the stop that followed killed a delivery that was on its way to showing the
     * notification. The cross-process lock does not close that window: the delivery may
     * not have taken the lock yet when the re-arm took it first, and the lock protects
     * the app's critical section — it does not stop systemd from starting a process that
     * is waiting for it.
     *
     * ## What is refused, and what is left alone
     *
     * - the service is running after the timer is stopped: a delivery is in flight, so
     *   the re-arm gives up on this reminder and leaves the delivery alone. It does not
     *   wait for the service — the delivery may be waiting for the very lock this call
     *   holds;
     * - the state of the service cannot be established: unknown is not absent, so the
     *   delivery is left alone and nothing is created;
     * - the timer could not be confirmed stopped: the old timer may still be armed, and
     *   one reminder must never have two timers.
     *
     * ## Why the service is stopped at all
     *
     * Only after it has been confirmed not running, so the stop cannot kill a delivery.
     * The stop releases the unit name for the replacement — `systemd-run` refuses to
     * create a transient unit whose name is taken.
     */
    private suspend fun stopTimerAndConfirmNoDelivery(unit: String) {
        val timerStopExit = runCommand(listOf(SYSTEMCTL, "--user", "stop", "$unit.timer"))
        if (timerStopExit != 0) {
            // The stop was refused. Ask whether the timer is nevertheless gone: a unit
            // that was already reaped answers "no such unit" — a confirmed absence —
            // while a manager that did not answer leaves it unknown.
            val timerIsActiveExit = runCommand(listOf(SYSTEMCTL, "--user", "is-active", "$unit.timer"))
            if (!confirmedStopped(timerIsActiveExit)) {
                error(
                    "systemctl stop failed for '$unit.timer' (stopExit=$timerStopExit, " +
                        "timerIsActiveExit=$timerIsActiveExit). The reminder was NOT re-armed: " +
                        "the old timer may still be armed, and one reminder must never have " +
                        "two timers.",
                )
            }
        }

        // The timer is gone, so systemd can no longer start a delivery of this reminder.
        // Only now is the service looked at, and only a service that is confirmed not
        // running may be stopped below.
        when (inspectService(unit)) {
            ServiceState.RUNNING -> {
                error(
                    "The delivery of unit '$unit' started while the old timer was being " +
                        "stopped. The reminder was NOT re-armed: a running delivery must " +
                        "not be stopped, and no unit was created.",
                )
            }

            ServiceState.UNKNOWN -> {
                error(
                    "The state of '$unit.service' could not be established after the old " +
                        "timer was stopped. The reminder was NOT re-armed: an unknown state " +
                        "is not an absent service, and no unit was created.",
                )
            }

            ServiceState.STOPPED -> {
                // Confirmed not running: the stop below cannot kill a delivery.
            }
        }

        // The service is confirmed not running, so stopping it cannot kill a delivery.
        // The stop releases the unit name for the replacement.
        val serviceStopExit = runCommand(listOf(SYSTEMCTL, "--user", "stop", "$unit.service"))
        if (serviceStopExit != 0) {
            val serviceIsActiveExit = runCommand(listOf(SYSTEMCTL, "--user", "is-active", "$unit.service"))
            if (!confirmedStopped(serviceIsActiveExit)) {
                error(
                    "systemctl stop failed for '$unit.service' (stopExit=$serviceStopExit, " +
                        "serviceIsActiveExit=$serviceIsActiveExit). The reminder was NOT " +
                        "re-armed: the old unit may still be there, and a replacement would " +
                        "give one reminder two units.",
                )
            }
        }
    }

    /**
     * The part of a unit's command line that says whose reminder it is and which moment it
     * is armed for.
     *
     * The unit is created with `fire-reminder <reminderId> <userId> <fireAt>`, and systemd
     * reports that command line back in the service's `ExecStart` property. The marker is
     * the arguments without the launcher path, so it does not depend on where the app was
     * installed.
     */
    private fun armMarker(reminder: Reminder): String =
        listOf(
            JvmReminderFireCommand.COMMAND,
            reminder.id.value,
            reminder.userId.value,
            reminder.fireAt.toString(),
        ).joinToString(" ")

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

        armUnit(reminder)
    }

    /**
     * Creates the transient timer for [reminder].
     *
     * The one place that knows the shape of the unit, shared by [schedule] (which always
     * replaces) and [ensureArmed] (which replaces only when it has to). The caller has
     * already established that the name is free and that the moment is still ahead.
     */
    private suspend fun armUnit(reminder: Reminder) {
        val unit = unitName(reminder.userId, reminder.id)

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
                // The fire moment the unit is armed for. It travels with the unit because
                // the row it belongs to can move: the user re-times the reminder, or a
                // calendar sync moves the task, and the row keeps the same id — so the id
                // alone cannot tell the delivery that this unit is no longer the unit the
                // row has. The delivery compares the two and skips a fire that belongs to a
                // moment the row no longer names.
                add(reminder.fireAt.toString())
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
     * Stops the timer and its service, and reports what was achieved.
     *
     * ## The policy, in one place
     *
     * | What was observed | What it means | Outcome |
     * |---|---|---|
     * | both stops exited 0 | the unit is stopped | confirmed |
     * | a stop failed and `is-active` says inactive or "no such unit" | there was nothing to stop, or it is not running | confirmed (idempotent) |
     * | a stop failed and `is-active` says active | the unit is still armed | unconfirmed |
     * | a stop failed and the manager did not answer | nobody knows | unconfirmed |
     * | the user manager is unreachable before any command is sent | nobody was asked | unconfirmed |
     *
     * The distinction that matters is between "confirmed not armed" and "not known". A
     * missing unit is a successful cancellation — the state being asked for is already
     * true — while an unreachable manager is an unknown state that must not be reported
     * as a success.
     *
     * ## Why this never throws
     *
     * A cancellation runs on cleanup paths: deleting a task, dropping a due date,
     * rolling back a failed schedule. A cancellation that throws makes those paths fail,
     * and a cleanup that always fails makes the operation it cleans up after impossible —
     * the user could never delete a task whose alarm the platform stopped tracking. The
     * unconfirmed case is therefore *reported* ([ReminderCancelOutcome.Unconfirmed]) and
     * logged, not raised.
     */
    override suspend fun cancel(
        id: ReminderId,
        userId: UserId,
    ): ReminderCancelOutcome {
        // The scheduling capability alone, not the conjunction: a unit that was armed while
        // notifications worked must still be stoppable after they stopped working.
        //
        // Measured now, not remembered: a manager that came back with the next login
        // session must be addressed, and a cancellation that answered "cancelled" from a
        // cached answer would have skipped the unit that was still armed.
        val unit = unitName(userId, id)
        // An unreachable manager is an **unknown** state, not an absent unit. The timer
        // this app armed earlier may still be armed, and answering "cancelled" without
        // having addressed anybody would be a claim the platform cannot back: the caller
        // would go on believing the alarm is gone while it is still live. So the answer
        // is `Unconfirmed` — the same answer the stop path gives when the manager does
        // not answer, reached before any command is sent.
        // Same lock as schedule: an arm and a cancel for one unit must not interleave their
        // stop/create calls.
        val outcome =
            if (!schedulingAvailable) {
                ReminderCancelOutcome.Unconfirmed(
                    "the systemd user manager is unavailable, so the stopped state of '$unit' " +
                        "could not be confirmed; the unit may still be armed",
                )
            } else {
                unitMutationMutex.withLock {
                    val result = stopUnit(unit)
                    when (result.state) {
                        StopState.STOPPED, StopState.ABSENT -> {
                            ReminderCancelOutcome.Cancelled
                        }

                        StopState.STILL_ARMED -> {
                            ReminderCancelOutcome.Unconfirmed(
                                "systemctl stop failed for '$unit' and the unit is still active " +
                                    "(timerExit=${result.timerExit}, serviceExit=${result.serviceExit}, " +
                                    "timerIsActiveExit=${result.timerIsActiveExit}, " +
                                    "serviceIsActiveExit=${result.serviceIsActiveExit}); " +
                                    "the unit may still be armed.",
                            )
                        }

                        StopState.UNKNOWN -> {
                            ReminderCancelOutcome.Unconfirmed(
                                "systemctl stop failed for '$unit' and its stopped state could not be " +
                                    "confirmed (timerExit=${result.timerExit}, serviceExit=${result.serviceExit}, " +
                                    "timerIsActiveExit=${result.timerIsActiveExit}, " +
                                    "serviceIsActiveExit=${result.serviceIsActiveExit}); the systemd user " +
                                    "manager may be unreachable and the unit may still be armed.",
                            )
                        }
                    }
                }
            }
        if (outcome is ReminderCancelOutcome.Unconfirmed) {
            logger.e { "Reminder cancel for '$unit' was not confirmed: ${outcome.reason}" }
        }
        return outcome
    }

    /**
     * Stops the timer and its service and classifies what happened.
     *
     * The exit codes of `systemctl stop` are not enough on their own: a non-zero exit is
     * what a **missing** unit looks like (systemd exits 5, "unit not loaded"), and it is
     * also what an **unreachable manager** looks like. Those two must not be confused —
     * the first is an idempotent success, the second is an unknown state — so a failed
     * stop is followed by an `is-active` probe that can tell them apart.
     */
    private suspend fun stopUnit(unit: String): StopResult {
        val timerExit = runCommand(listOf("systemctl", "--user", "stop", "$unit.timer"))
        // The service may already be running even after its timer is stopped — a stop of
        // the timer alone would let a due reminder fire after the user cancelled it.
        val serviceExit = runCommand(listOf("systemctl", "--user", "stop", "$unit.service"))
        if (timerExit == 0 && serviceExit == 0) {
            return StopResult(StopState.STOPPED, timerExit, serviceExit)
        }

        // A non-zero stop is normal for a unit that was already reaped: systemd exits 5
        // ("unit not loaded"). `is-active` distinguishes that confirmed absence from a
        // manager/query failure. A reachable manager answers 0 (active), 3 (inactive) or
        // 4 (no such unit); 1 means the manager/transport failed and -1 is our timeout or
        // interrupt sentinel. Treating 1/-1 as "inactive" would fail open and arm a replacement
        // while the old unit may still be live, so those states are unknown, not absent.
        val timerIsActiveExit = runCommand(listOf("systemctl", "--user", "is-active", "$unit.timer"))
        val serviceIsActiveExit = runCommand(listOf("systemctl", "--user", "is-active", "$unit.service"))

        val state =
            when {
                timerIsActiveExit == 0 || serviceIsActiveExit == 0 -> {
                    StopState.STILL_ARMED
                }

                confirmedStopped(timerIsActiveExit) && confirmedStopped(serviceIsActiveExit) -> {
                    StopState.ABSENT
                }

                else -> {
                    StopState.UNKNOWN
                }
            }
        return StopResult(state, timerExit, serviceExit, timerIsActiveExit, serviceIsActiveExit)
    }

    /** Whether an `is-active` exit code proves the unit is not running. */
    private fun confirmedStopped(isActiveExit: Int): Boolean =
        isActiveExit == IS_ACTIVE_INACTIVE_EXIT || isActiveExit == IS_ACTIVE_NO_SUCH_UNIT_EXIT

    /**
     * Stops the timer and its service before arming a replacement.
     *
     * A non-zero exit is not always fatal (`stop` can fail for a missing unit), so we
     * only fail closed when the old unit still appears active after the stop attempt, or
     * when its state could not be established at all. This preserves safe re-cancel of
     * missing units while preventing a false-positive "rescheduled" result when systemd
     * refused to stop a still-present old unit.
     */
    private suspend fun stopUnitOrThrow(unit: String) {
        val result = stopUnit(unit)
        when (result.state) {
            StopState.STOPPED, StopState.ABSENT -> {
                return
            }

            StopState.STILL_ARMED -> {
                error(
                    "systemctl stop failed for '$unit' (timerExit=${result.timerExit}, " +
                        "serviceExit=${result.serviceExit}, " +
                        "timerActive=${result.timerIsActiveExit == 0}, " +
                        "serviceActive=${result.serviceIsActiveExit == 0}). The reminder was NOT " +
                        "rescheduled because the old unit may still be armed.",
                )
            }

            StopState.UNKNOWN -> {
                // The manager is unreachable or the query itself failed, so the old unit's state is
                // unknown. Do not create the replacement: that could leave two timers or resurrect a
                // unit the user cancelled. The exit codes are the only diagnostics available here.
                error(
                    "systemctl stop failed for '$unit' and its stopped state could not be confirmed " +
                        "(timerExit=${result.timerExit}, serviceExit=${result.serviceExit}, " +
                        "timerIsActiveExit=${result.timerIsActiveExit}, " +
                        "serviceIsActiveExit=${result.serviceIsActiveExit}). " +
                        "The reminder was NOT rescheduled because the systemd user manager may be " +
                        "unreachable and the old unit may still be armed.",
                )
            }
        }
    }

    /** What a stop attempt established about one unit. */
    private enum class StopState {
        /** Both stops succeeded: the unit is stopped. */
        STOPPED,

        /** The unit is confirmed not running — it was never there, or it is inactive. */
        ABSENT,

        /** The unit is confirmed still running: the stop was refused. */
        STILL_ARMED,

        /** The manager did not answer, so the unit's state is unknown. */
        UNKNOWN,
    }

    /** The exit codes behind a [StopState], kept so every failure is diagnosable. */
    private data class StopResult(
        val state: StopState,
        val timerExit: Int,
        val serviceExit: Int,
        val timerIsActiveExit: Int = -1,
        val serviceIsActiveExit: Int = -1,
    )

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
    ): ReminderCancelOutcome {
        // Same rule as the single-unit cancellation: without a manager nobody can say
        // whether the units of this task are still armed.
        if (!schedulingAvailable) {
            val reason =
                "the systemd user manager is unavailable, so the stopped state of the " +
                    "reminders of task $taskId could not be confirmed; their units may " +
                    "still be armed"
            logger.e { "Reminder cancel for task $taskId was not confirmed: $reason" }
            return ReminderCancelOutcome.Unconfirmed(reason)
        }
        val outcomes =
            reminderRepo
                .watchByTask(taskId)
                .first()
                .filter { it.userId == userId }
                .map { cancel(it.id, it.userId) }
        // Pessimistic on purpose: a caller that learns about one unconfirmed alarm learns
        // about all of them, because it cannot tell which unit is still armed either.
        return outcomes.firstOrNull { it is ReminderCancelOutcome.Unconfirmed }
            ?: ReminderCancelOutcome.Cancelled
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
            System
                .getenv(DBUS_SESSION_BUS_ADDRESS_ENV)
                ?.takeIf { it.isNotBlank() }
                ?: System
                    .getenv(XDG_RUNTIME_DIR_ENV)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { "unix:path=$it/bus" }
    }
}

/**
 * The two host facts the Desktop scheduling capability is made of.
 *
 * ## Why they are two facts and not one
 *
 * They have different lifetimes, and measuring them the same way is what made the
 * capability wrong in both directions:
 *
 * - [installed] — are the systemd binaries on this host? An installed binary stays
 *   installed, so this is measured **once** and remembered;
 * - [managerReachable] — does the `systemd --user` manager answer *now*? The manager
 *   belongs to the login session: it is gone when the user logs out and back when they
 *   log in again, so this is measured **at every check**.
 *
 * A single cached answer froze the capability at the state of the environment when the
 * app started: a host that regained its manager kept reporting that it could not arm
 * anything — and a cancellation answered "cancelled" without ever addressing the
 * manager that was there — while a host that lost its manager kept reporting that it
 * could.
 */
class SystemdHostCapability(
    /** The immutable half: are the systemd binaries installed? Measured once. */
    val installed: () -> Boolean = ::probeSystemdInstalled,
    /** The mutable half: does the user manager answer right now? Measured at every check. */
    val managerReachable: () -> Boolean = ::probeUserManagerReachable,
)

/**
 * Whether the systemd binaries are installed on this host.
 *
 * `systemd-run --user --version` proves the binary exists but does not contact the user
 * manager. The answer cannot change while the app runs, so this half is measured once.
 */
internal fun probeSystemdInstalled(
    runCommand: (List<String>) -> Int = { Subprocess.runQuietly(it, JvmReminderScheduler.SUBPROCESS_TIMEOUT_MS) },
): Boolean = runCommand(listOf(JvmReminderScheduler.SYSTEMD_RUN, "--user", "--version")) == 0

/**
 * Whether a `systemd --user` manager is actually reachable on this host, right now.
 *
 * `systemctl --user show-environment` is a read-only request that does contact the
 * manager, so it distinguishes "binary installed" from "user session unavailable"
 * (container/SSH session without a user manager).
 *
 * The answer belongs to the login session: the manager goes away with the session and
 * comes back with the next one. It is therefore measured at every check, not remembered
 * for the lifetime of the process.
 */
internal fun probeUserManagerReachable(
    runCommand: (List<String>) -> Int = { Subprocess.runQuietly(it, JvmReminderScheduler.SUBPROCESS_TIMEOUT_MS) },
): Boolean = runCommand(listOf(JvmReminderScheduler.SYSTEMCTL, "--user", "show-environment")) == 0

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
