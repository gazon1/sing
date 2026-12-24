package com.singularity.todo.feature.reminders

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.process.Subprocess
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotifier
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.TestUsers
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The re-arm's question: what is armed already, and what may be touched.
 *
 * ## The defect this pins
 *
 * The launch-time re-arm armed every future reminder the way an edit arms one: stop the
 * same-named unit, then create it again. `systemd-run` refuses to create a unit whose
 * name is taken, so the stop is not an implementation detail — it is what makes the
 * creation possible at all.
 *
 * That makes the re-arm destructive on every launch: the timer that is working right now
 * is stopped first, and if the creation then fails — a transient systemd error, a full
 * user manager, a manager that just went away — the reminder is left in the database
 * with no alarm behind it. The row says it is set, and it will not arrive.
 *
 * ## The property under test
 *
 * A timer that is armed **for this reminder and this moment** is left exactly as it is.
 * The unit name cannot answer that question — it is reused when the reminder is
 * re-timed, because the id is the same — so the unit's own command line is read: it says
 * whose reminder the unit is and which moment it was armed for.
 *
 * The other half of the property is what must **not** happen: an unknown state is not an
 * absent unit. A manager that does not answer leaves the timer alone and fails the arm,
 * rather than being read as "there is nothing to keep".
 */
@Tag("fast")
class JvmReminderSchedulerEnsureArmedTest {
    /** The moment every reminder in this file is armed for. */
    private val fireAt = 1_800_000_000_000L

    /**
     * A host that answers with whatever the scenario needs.
     *
     * Every command is scripted: the probe that says whether a timer is armed, the probe
     * that says whether the **service** of the same unit is running, the `show` that reads
     * the unit's command line, the stops, and the creation.
     *
     * The timer and the service are answered separately, because they are two halves of
     * one delivery and they are in different states at the very moment that matters: the
     * timer has gone inactive and the service is still delivering.
     */
    private class ScriptedHost(
        private val timerIsActiveExit: Int = 0,
        /**
         * The state of the service of the same unit.
         *
         * The default is "loaded but not running": a service that is not delivering.
         */
        private val serviceIsActiveExit: Int = IS_ACTIVE_INACTIVE,
        /**
         * The states of the service of the same unit, one per probe, in order.
         *
         * A host that answers differently the first and the second time is how a race is
         * scripted: the delivery that starts *between* two probes is the whole point of
         * the test, and a host that answers the same every time cannot show it. The last
         * answer is repeated for every further probe.
         */
        private val serviceIsActiveExits: List<Int> = emptyList(),
        private val shownExecStart: String? = null,
        private val showExit: Int = 0,
        private val stopExit: Int = 0,
        private val runExit: Int = 0,
    ) {
        val calls = mutableListOf<List<String>>()

        /** How many times the service of the unit has been asked about. */
        private var serviceProbes = 0

        fun exitFor(argv: List<String>): Int =
            when {
                argv.getOrNull(2) == "is-active" -> {
                    if (argv.getOrNull(3)?.endsWith(".service") == true) {
                        val scripted = serviceIsActiveExits
                        val answer =
                            if (scripted.isEmpty()) {
                                serviceIsActiveExit
                            } else {
                                scripted[serviceProbes.coerceAtMost(scripted.lastIndex)]
                            }
                        serviceProbes += 1
                        answer
                    } else {
                        timerIsActiveExit
                    }
                }

                argv.getOrNull(2) == "stop" -> {
                    stopExit
                }

                argv.getOrNull(2) == "show" -> {
                    showExit
                }

                argv.getOrNull(0) == "systemd-run" -> {
                    runExit
                }

                else -> {
                    0
                }
            }

        fun capturedFor(argv: List<String>): Subprocess.CapturedCommand =
            if (argv.getOrNull(2) == "show") {
                Subprocess.CapturedCommand(showExit, shownExecStart.orEmpty())
            } else {
                Subprocess.CapturedCommand(0, "")
            }

        /** Whether a call to [systemd-run] was made. */
        val armed: Boolean get() = calls.any { it.getOrNull(0) == "systemd-run" }

        /** Whether any unit was stopped. */
        val stopped: Boolean get() = calls.any { it.getOrNull(2) == "stop" }

        /**
         * Whether the **service** of the unit was stopped.
         *
         * The stop of a service is the operation that kills a delivery, so it is counted
         * separately from the stop of a timer.
         */
        val serviceStopped: Boolean
            get() = calls.any { it.getOrNull(2) == "stop" && it.getOrNull(3)?.endsWith(".service") == true }

        companion object {
            /** `systemctl is-active` exit code: the unit is loaded but not running. */
            const val IS_ACTIVE_INACTIVE = 3

            /** `systemctl is-active` exit code: there is no such unit. */
            const val IS_ACTIVE_NO_SUCH_UNIT = 4

            /** `systemctl is-active` exit code: the manager did not answer. */
            const val IS_ACTIVE_UNREACHABLE = 1
        }
    }

    private fun scheduler(host: ScriptedHost) =
        JvmReminderScheduler(
            clock = FakeClock(),
            reminderRepo = FakeReminderRepository(),
            notifier = FakeNotifier(supported = true),
            sessionBusAddress = "unix:path=/run/user/1000/bus",
            launcherPath = "/opt/singularity-todo/bin/singularity-todo",
            runCommand = { argv ->
                host.calls += argv
                host.exitFor(argv)
            },
            runCommandCapturing = { argv ->
                host.calls += argv
                host.capturedFor(argv)
            },
            hostCapability =
                SystemdHostCapability(
                    installed = { true },
                    managerReachable = { true },
                ),
        )

    private fun reminder(
        id: ReminderId = ReminderId("r1"),
        userId: UserId = TestUsers.DEFAULT,
        fireAt: Long = this.fireAt,
    ) = Reminder(
        id = id,
        taskId = TaskId("t1"),
        userId = userId,
        type = ReminderType.Gentle,
        offsetMinutes = 15,
        fireAt = fireAt,
        recurringPattern = null,
    )

    /** What systemd reports back for a unit armed for this reminder and this moment. */
    private fun execStartFor(
        reminder: Reminder,
        armedFireAt: Long = reminder.fireAt,
    ): String =
        "{ path=/opt/singularity-todo/bin/singularity-todo ; " +
            "argv[]=/opt/singularity-todo/bin/singularity-todo " +
            "${JvmReminderFireCommand.COMMAND} ${reminder.id.value} ${reminder.userId.value} " +
            "$armedFireAt ; ignore_errors=no ; start_time=[...] ; stop_time=[...] ; pid=0 ; " +
            "status=0/0 }"

    /**
     * The property: a timer that is armed for this moment is not touched.
     *
     * Nothing is stopped and nothing is created. That is the whole point: a timer that
     * survives a launch untouched cannot be taken away by a transient failure of the
     * creation that follows it.
     */
    @Test
    fun `an alarm armed for this moment is left alone`() =
        runTest {
            val r = reminder()
            val host = ScriptedHost(shownExecStart = execStartFor(r))

            val outcome = scheduler(host).ensureArmed(r)

            assertEquals(ReminderArming.Outcome.AlreadyArmed, outcome)
            assertFalse(host.stopped, "an armed timer must not be stopped: ${host.calls}")
            assertFalse(host.armed, "an armed timer must not be created again: ${host.calls}")
        }

    /**
     * A reminder with no timer at all is armed the ordinary way.
     *
     * The re-arm exists for the reminders whose timer died with the user manager, and
     * those must still be armed.
     */
    @Test
    fun `a reminder without a timer is armed`() =
        runTest {
            val r = reminder()
            // `is-active` answering 4: the manager says there is no such unit.
            val host = ScriptedHost(timerIsActiveExit = 4)

            val outcome = scheduler(host).ensureArmed(r)

            assertEquals(ReminderArming.Outcome.Armed, outcome)
            assertTrue(host.armed, "the timer must be created: ${host.calls}")
            val run = host.calls.first { it.getOrNull(0) == "systemd-run" }
            assertTrue(
                run.contains("--on-calendar=@${r.fireAt / 1000}"),
                "the timer must be armed for the moment of the row: $run",
            )
            assertTrue(run.contains(r.fireAt.toString()), "the unit must carry the moment: $run")
        }

    /**
     * A timer armed for another moment is replaced.
     *
     * The reminder was re-timed and the old timer is still there. The old timer cannot
     * deliver anything any more — the delivery compares the moment the timer fired for
     * with the moment the row names — so it is replaced rather than kept.
     */
    @Test
    fun `an alarm armed for another moment is replaced`() =
        runTest {
            val r = reminder()
            val host = ScriptedHost(shownExecStart = execStartFor(r, armedFireAt = r.fireAt - 60_000L))

            val outcome = scheduler(host).ensureArmed(r)

            assertEquals(ReminderArming.Outcome.Armed, outcome)
            assertTrue(host.stopped, "the stale unit must be stopped: ${host.calls}")
            assertTrue(host.armed, "the replacement must be created: ${host.calls}")
        }

    /**
     * A stale timer is replaced even when the delivery service is unavailable.
     *
     * #3707: the timer is armed for an obsolete moment and the `.service` of the same unit is
     * loaded but not running — the Desktop delivery service is currently down. The old timer no
     * longer represents the row, so it is replaced rather than preserved merely because
     * delivery is unavailable. This is a scheduling result ([ReminderArming.Outcome.Armed]),
     * not a claim that a notification was or can be delivered; notification capability is a
     * separate concern (#3632). The replacement is armed for the *current* row moment, not the
     * stale one. A replacement that cannot be confirmed still throws and is not reported as
     * armed (`a failed creation is not an armed alarm`).
     */
    @Test
    fun `a stale timer is replaced when the delivery service is unavailable`() =
        runTest {
            val r = reminder()
            val staleFireAt = r.fireAt - 60_000L
            val host =
                ScriptedHost(
                    timerIsActiveExit = 0,
                    // The delivery service of the same unit is loaded but not running: the
                    // Desktop delivery path is currently unavailable.
                    serviceIsActiveExit = ScriptedHost.IS_ACTIVE_INACTIVE,
                    shownExecStart = execStartFor(r, armedFireAt = staleFireAt),
                )

            val outcome = scheduler(host).ensureArmed(r)

            assertEquals(ReminderArming.Outcome.Armed, outcome)
            assertTrue(host.stopped, "the stale timer must be stopped: ${host.calls}")
            assertTrue(host.armed, "the replacement timer must be created: ${host.calls}")
            val run = host.calls.first { it.getOrNull(0) == "systemd-run" }
            val argv = run.joinToString(" ")
            assertTrue(
                argv.contains("--on-calendar=@${r.fireAt / 1000}"),
                "the replacement must use the current fire moment, not the stale $staleFireAt: $argv",
            )
            assertTrue(
                argv.contains(
                    "${JvmReminderFireCommand.COMMAND} ${r.id.value} ${r.userId.value} ${r.fireAt}",
                ),
                "the unit argv must name the current moment ${r.fireAt}, not $staleFireAt: $argv",
            )
            assertFalse(
                argv.contains(staleFireAt.toString()),
                "the replacement argv must not carry the stale moment $staleFireAt: $argv",
            )
        }

    /**
     * A unit that belongs to another reminder is not trusted, even at the right moment.
     *
     * The check is about the reminder and the moment together: a unit whose command line
     * names a different reminder is not this reminder's alarm, whatever moment it carries.
     */
    @Test
    fun `an alarm that belongs to another reminder is replaced`() =
        runTest {
            val r = reminder()
            val other = reminder(id = ReminderId("r-other"))
            val host = ScriptedHost(shownExecStart = execStartFor(other))

            val outcome = scheduler(host).ensureArmed(r)

            assertEquals(ReminderArming.Outcome.Armed, outcome)
            assertTrue(host.stopped, "a unit of another reminder must be stopped: ${host.calls}")
            assertTrue(host.armed, "the replacement must be created: ${host.calls}")
        }

    /**
     * An unreachable manager is not an absent unit.
     *
     * `is-active` answering 1 means the manager did not answer. The state of the timer is
     * unknown, and unknown is not absent: nothing is stopped, nothing is created, and the
     * arm fails loudly instead of destroying a timer nobody could look at.
     */
    @Test
    fun `an unreachable manager leaves the timer alone and fails the arm`() =
        runTest {
            val r = reminder()
            val host = ScriptedHost(timerIsActiveExit = 1)

            val failure = assertFailsWith<IllegalStateException> { scheduler(host).ensureArmed(r) }

            assertTrue(
                "unknown state is not an absent unit" in failure.message.orEmpty(),
                "the failure must say why nothing was touched: ${failure.message}",
            )
            assertFalse(host.stopped, "an unknown state must not stop anything: ${host.calls}")
            assertFalse(host.armed, "an unknown state must not create anything: ${host.calls}")
        }

    /**
     * A unit whose command line cannot be read is an unknown state too.
     *
     * The timer is armed — `is-active` says so — but what it is armed for cannot be read,
     * so it cannot be claimed to be this reminder's alarm.
     */
    @Test
    fun `an alarm whose command line cannot be read is not trusted`() =
        runTest {
            val r = reminder()
            val host = ScriptedHost(showExit = 1, shownExecStart = null)

            assertFailsWith<IllegalStateException> { scheduler(host).ensureArmed(r) }

            assertFalse(host.stopped, "an unreadable unit must not be stopped: ${host.calls}")
            assertFalse(host.armed, "an unreadable unit must not be replaced: ${host.calls}")
        }

    /**
     * A failed creation is not an armed alarm.
     *
     * The arm throws, so the caller — the re-arm pass — counts it as a failure and says
     * so, instead of reporting a reminder as armed when no timer exists.
     */
    @Test
    fun `a failed creation is not an armed alarm`() =
        runTest {
            val r = reminder()
            val host = ScriptedHost(timerIsActiveExit = 4, runExit = 1)

            val failure = assertFailsWith<IllegalStateException> { scheduler(host).ensureArmed(r) }

            assertTrue("systemd-run exited 1" in failure.message.orEmpty(), "unexpected: ${failure.message}")
        }

    /**
     * The ordinary arming still replaces the unit.
     *
     * The ensure path is the re-arm's; an edit still means "this reminder is now at this
     * moment", and its unit has to give way to the new one.
     */
    @Test
    fun `the ordinary arming still replaces the unit`() =
        runTest {
            val r = reminder()
            val host = ScriptedHost(shownExecStart = execStartFor(r))

            scheduler(host).schedule(r)

            assertTrue(host.stopped, "the old unit must be stopped: ${host.calls}")
            assertTrue(host.armed, "the new unit must be created: ${host.calls}")
        }

    /**
     * A delivery that is running is never stopped by a re-arm.
     *
     * ## The defect this pins
     *
     * A `systemd --user` transient timer that has fired goes **inactive** while its service
     * — the delivery — keeps running: the delivery shows the notification and takes the
     * cross-process lock, and the timer is already gone while it does that.
     *
     * The re-arm read the timer alone. "The timer is inactive" became "there is no unit
     * here", the unit was stopped, and the stop killed the running delivery: the reminder
     * stayed in the database and no notification arrived. The cross-process lock did not
     * save it either — the delivery may not have taken the lock yet when the re-arm took
     * it first.
     *
     * So the service is asked about before anything is stopped, and a running service is
     * left alone: nothing is stopped, nothing is created, and the re-arm reports the state
     * it found instead of claiming a success.
     */
    @Test
    fun `a delivery that is still running is not stopped`() =
        runTest {
            val r = reminder()
            // The timer has gone inactive; the service of the same unit is delivering.
            val host =
                ScriptedHost(
                    timerIsActiveExit = ScriptedHost.IS_ACTIVE_INACTIVE,
                    serviceIsActiveExit = 0,
                )

            val failure = assertFailsWith<IllegalStateException> { scheduler(host).ensureArmed(r) }

            assertTrue(
                "still running" in failure.message.orEmpty(),
                "the failure must report the state it found: ${failure.message}",
            )
            assertFalse(
                host.stopped,
                "a running delivery must not be stopped: ${host.calls}",
            )
            assertFalse(
                host.armed,
                "nothing may be created while a delivery is running: ${host.calls}",
            )
        }

    /**
     * A timer that is gone and a delivery that is gone leave nothing to protect.
     *
     * This is the ordinary case of the re-arm: the user manager restarted and took the
     * transient unit with it, so neither the timer nor the service is there any more and
     * the reminder has to be armed again.
     */
    @Test
    fun `a reminder whose timer and delivery are both gone is armed`() =
        runTest {
            val r = reminder()
            val host =
                ScriptedHost(
                    timerIsActiveExit = ScriptedHost.IS_ACTIVE_NO_SUCH_UNIT,
                    serviceIsActiveExit = ScriptedHost.IS_ACTIVE_NO_SUCH_UNIT,
                )

            val outcome = scheduler(host).ensureArmed(r)

            assertEquals(ReminderArming.Outcome.Armed, outcome)
            assertTrue(host.armed, "the timer must be created: ${host.calls}")
            val run = host.calls.first { it.getOrNull(0) == "systemd-run" }
            assertTrue(
                run.contains("--on-calendar=@${r.fireAt / 1000}"),
                "the timer must be armed for the moment of the row: $run",
            )
        }

    /**
     * An unreadable service state is not an absent service.
     *
     * The manager did not answer, so nothing is known about the delivery. Reading that as
     * "the service is not running" would let the re-arm stop the unit — the very thing
     * that kills a delivery — so nothing is stopped and nothing is created.
     */
    @Test
    fun `an unreadable service state stops nothing`() =
        runTest {
            val r = reminder()
            val host =
                ScriptedHost(
                    timerIsActiveExit = ScriptedHost.IS_ACTIVE_INACTIVE,
                    serviceIsActiveExit = ScriptedHost.IS_ACTIVE_UNREACHABLE,
                )

            val failure = assertFailsWith<IllegalStateException> { scheduler(host).ensureArmed(r) }

            assertTrue(
                "unknown state is not an absent unit" in failure.message.orEmpty(),
                "the failure must say why nothing was touched: ${failure.message}",
            )
            assertFalse(host.stopped, "an unknown state must not stop anything: ${host.calls}")
            assertFalse(host.armed, "an unknown state must not create anything: ${host.calls}")
        }

    /**
     * A stale timer is not replaced while its service is delivering.
     *
     * The timer is armed for another moment, so it looks replaceable — but the service of
     * the same unit is running, and that is a delivery in flight. The re-arm stops nothing
     * and creates nothing.
     */
    @Test
    fun `a stale timer is not replaced while its service is delivering`() =
        runTest {
            val r = reminder()
            val host =
                ScriptedHost(
                    timerIsActiveExit = 0,
                    serviceIsActiveExit = 0,
                    shownExecStart = execStartFor(r, armedFireAt = r.fireAt - 60_000L),
                )

            assertFailsWith<IllegalStateException> { scheduler(host).ensureArmed(r) }

            assertFalse(host.stopped, "a running delivery must not be stopped: ${host.calls}")
            assertFalse(host.armed, "nothing may be created while a delivery is running: ${host.calls}")
        }

    /**
     * The ordinary arming still replaces a unit whose service is running.
     *
     * The conservative policy belongs to the **re-arm** only. An edit is an explicit
     * "this reminder is now at this moment": the old unit has to give way to the new one,
     * and the new check must not stand in the way of that replacement.
     */
    @Test
    fun `the ordinary arming still replaces a unit whose service is running`() =
        runTest {
            val r = reminder()
            val host =
                ScriptedHost(
                    timerIsActiveExit = 0,
                    serviceIsActiveExit = 0,
                    shownExecStart = execStartFor(r),
                )

            scheduler(host).schedule(r)

            assertTrue(host.stopped, "the old unit must be stopped: ${host.calls}")
            assertTrue(host.armed, "the new unit must be created: ${host.calls}")
        }

    /**
     * A delivery that starts between the two probes is not killed.
     *
     * ## The defect this pins
     *
     * The re-arm asked about the service, was told "not running", and then stopped the
     * unit — timer *and* service. Those two moments are not one: between them the timer
     * can fire and systemd can start the delivery. The stop that followed then killed a
     * notification that was on its way out, and the reminder was left in the database
     * with no alarm and no notification.
     *
     * The cross-process lock does not close that window. The delivery may not have taken
     * the lock yet when the re-arm took it first, and the lock protects the app's
     * critical section — it does not stop systemd from starting a process that is
     * waiting for it.
     *
     * The host below answers the first probe with "inactive" and the second with
     * "active": the delivery starts exactly in the window.
     */
    @Test
    fun `a delivery that starts between the probes is not stopped`() =
        runTest {
            val r = reminder()
            val host =
                ScriptedHost(
                    // The timer is armed for another moment, so it looks replaceable.
                    timerIsActiveExit = 0,
                    shownExecStart = execStartFor(r, armedFireAt = r.fireAt - 60_000L),
                    // The first probe says "not running"; the second says "running": the
                    // delivery started in between.
                    serviceIsActiveExits = listOf(ScriptedHost.IS_ACTIVE_INACTIVE, 0),
                )

            val failure = assertFailsWith<IllegalStateException> { scheduler(host).ensureArmed(r) }

            assertTrue(
                "delivery" in failure.message.orEmpty(),
                "the failure must report the delivery it found: ${failure.message}",
            )
            assertFalse(
                host.serviceStopped,
                "a delivery that appeared must not be stopped: ${host.calls}",
            )
            assertFalse(
                host.armed,
                "nothing may be created while a delivery is running: ${host.calls}",
            )
        }
}
