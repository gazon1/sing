package com.singularity.todo.feature.reminders

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotifier
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.TestUsers
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a Desktop cancellation *reports*, and what it refuses to report.
 *
 * ## The defect this pins
 *
 * The cancellation used to ignore the exit codes of both `systemctl stop` calls and
 * return normally. That is a claim the platform could not back: "cancelled" said nothing
 * about whether the unit was really stopped, and a unit that was still armed — because
 * the stop was refused, or because the user manager was not answering — was reported as
 * cancelled all the same.
 *
 * ## The policy, and where each case comes from
 *
 * | What the platform said | What it means | Reported |
 * |---|---|---|
 * | both stops exited 0 | the unit is stopped | cancelled |
 * | a stop failed, `is-active` says inactive or "no such unit" | there was nothing to stop | cancelled (idempotent) |
 * | a stop failed, `is-active` says active | the unit is still armed | unconfirmed |
 * | the manager did not answer | nobody knows | unconfirmed |
 *
 * ## Why the unconfirmed case is reported and not raised
 *
 * A cancellation runs on cleanup paths — deleting a task, dropping a due date, rolling
 * back a failed schedule. A cancellation that throws makes those paths fail, and a
 * cleanup that always fails makes the operation it cleans up after impossible: the user
 * could never delete a task whose alarm the platform stopped tracking. So the unconfirmed
 * case is a value the caller can read, not an exception it has to catch.
 */
@Tag("fast")
class JvmReminderSchedulerCancelTest {
    /** Records the argv it was handed and answers with the exit code the scenario needs. */
    private class ScriptedRunner(private val exitFor: (List<String>) -> Int) {
        val calls = mutableListOf<List<String>>()

        fun run(argv: List<String>): Int {
            calls += argv
            return exitFor(argv)
        }
    }

    private fun scheduler(
        runner: ScriptedRunner,
        systemdInstalled: Boolean = true,
        managerReachable: Boolean? = null,
        notifier: FakeNotifier = FakeNotifier(supported = true),
        repo: FakeReminderRepository = FakeReminderRepository(),
    ) = JvmReminderScheduler(
        clock = FakeClock(),
        reminderRepo = repo,
        notifier = notifier,
        sessionBusAddress = "unix:path=/run/user/1000/bus",
        launcherPath = "/opt/singularity-todo/bin/singularity-todo",
        runCommand = { argv -> runner.run(argv) },
        // Both halves of the scheduling capability: the installed binary (immutable) and
        // the user manager that answers (mutable).
        hostCapability =
            SystemdHostCapability(
                installed = { systemdInstalled },
                managerReachable = { managerReachable ?: systemdInstalled },
            ),
    )

    private fun reminder(
        id: ReminderId = ReminderId("r1"),
        taskId: TaskId = TaskId("t1"),
        userId: UserId = TestUsers.DEFAULT,
    ) = Reminder(
        id = id,
        taskId = taskId,
        userId = userId,
        type = ReminderType.Gentle,
        offsetMinutes = 15,
        fireAt = 1_800_000_000_000L,
        recurringPattern = null,
    )

    /** Whether an argv is one of the two `stop` calls. */
    private fun List<String>.isStop(): Boolean = take(3) == listOf("systemctl", "--user", "stop")

    /** Whether an argv is one of the two `is-active` probes. */
    private fun List<String>.isProbe(): Boolean = take(3) == listOf("systemctl", "--user", "is-active")

    /**
     * The happy path, and the shape of the calls.
     *
     * Both the timer and the service are stopped: a stop of the timer alone would let a
     * due reminder fire after the user cancelled it, because the service may already be
     * running.
     */
    @Test
    fun `a confirmed stop is a successful cancellation`() =
        runTest {
            val runner = ScriptedRunner { 0 }
            val r = reminder()

            val outcome = scheduler(runner).cancel(r.id, r.userId)

            assertEquals(ReminderCancelOutcome.Cancelled, outcome)
            val unit = unitName(r.userId, r.id)
            assertEquals(
                listOf(
                    listOf("systemctl", "--user", "stop", "$unit.timer"),
                    listOf("systemctl", "--user", "stop", "$unit.service"),
                ),
                runner.calls,
                "both the timer and the service must be stopped",
            )
        }

    /**
     * A unit systemd has already reaped is the ordinary case on a machine that rebooted.
     *
     * `systemctl stop` answers 5 ("unit not loaded") for a unit that is not there, and
     * that is *not* a failure: the state being asked for — not armed — is already true.
     * The `is-active` probe is what tells "there was nothing" apart from "nobody
     * answered", and it is the difference between an idempotent success and an unknown
     * state.
     */
    @Test
    fun `a missing unit is an idempotent successful cancellation`() =
        runTest {
            val runner =
                ScriptedRunner { argv ->
                    if (argv.isStop()) 5 else 4 // is-active: no such unit
                }
            val r = reminder()

            val outcome = scheduler(runner).cancel(r.id, r.userId)

            assertEquals(
                ReminderCancelOutcome.Cancelled,
                outcome,
                "a unit that is not there is already stopped; cancelling it again is a success",
            )
        }

    /**
     * A refused stop is the case the old code hid.
     *
     * The manager answered, and it says the unit is still active. That is not an
     * idempotent success and not an unknown state: the unit is *armed*, and reporting
     * "cancelled" would be a false claim about a timer that will still fire.
     */
    @Test
    fun `a refused stop is reported as unconfirmed`() =
        runTest {
            val runner =
                ScriptedRunner { argv ->
                    if (argv.isStop()) 1 else 0 // is-active: the unit is active
                }
            val r = reminder()

            val outcome = scheduler(runner).cancel(r.id, r.userId)

            assertTrue(
                outcome is ReminderCancelOutcome.Unconfirmed,
                "a unit that is still active must not be reported as cancelled; got $outcome",
            )
            val reason = (outcome as ReminderCancelOutcome.Unconfirmed).reason
            assertTrue(
                reason.contains("still active") && reason.contains(unitName(r.userId, r.id)),
                "the reason must name the unit and say it is still armed: $reason",
            )
        }

    /**
     * An unreachable manager is the other half of "not known".
     *
     * `is-active` exits 1 when the manager or the transport failed, and -1 when our own
     * bounded wait timed out. Neither says anything about the unit, so the cancellation
     * cannot be confirmed — and cannot be denied either.
     */
    @Test
    fun `an unreachable manager is reported as unconfirmed`() =
        runTest {
            val runner =
                ScriptedRunner { argv ->
                    if (argv.isStop()) 1 else 1 // the manager did not answer
                }
            val r = reminder()

            val outcome = scheduler(runner).cancel(r.id, r.userId)

            assertTrue(
                outcome is ReminderCancelOutcome.Unconfirmed,
                "an unknown state must not be reported as a confirmed cancellation; got $outcome",
            )
            assertTrue(
                (outcome as ReminderCancelOutcome.Unconfirmed).reason.contains("could not be"),
                "the reason must say the stopped state could not be confirmed",
            )
        }

    /**
     * A timeout is the same unknown state, reached by our own bound rather than by the
     * manager's.
     *
     * The bounded host runner answers -1 for a child that never answered. That is not
     * evidence about the unit either.
     */
    @Test
    fun `a timed-out manager call is reported as unconfirmed`() =
        runTest {
            val runner = ScriptedRunner { -1 }
            val r = reminder()

            val outcome = scheduler(runner).cancel(r.id, r.userId)

            assertTrue(
                outcome is ReminderCancelOutcome.Unconfirmed,
                "a timeout says nothing about the unit; got $outcome",
            )
        }

    /**
     * The unconfirmed case is a value, not an exception.
     *
     * If it were raised, every cleanup path would fail on a host whose manager is
     * unreachable, and the user could never delete the task whose alarm is stuck. The
     * call here simply returns — an exception would fail the test.
     */
    @Test
    fun `an unconfirmed cancellation is reported rather than raised`() =
        runTest {
            val runner = ScriptedRunner { 1 }
            val r = reminder()

            val outcome = scheduler(runner).cancel(r.id, r.userId)

            assertTrue(
                outcome is ReminderCancelOutcome.Unconfirmed,
                "the cancellation must return an outcome instead of failing the cleanup path",
            )
        }

    /**
     * A whole task's reminders are one answer, and the pessimistic one.
     *
     * A caller that learns about one unconfirmed alarm learns about all of them: it
     * cannot tell which unit is still armed either, and a caller that acted on "all
     * cancelled" would re-arm a reminder whose old timer might still be live.
     */
    @Test
    fun `cancelling a task is unconfirmed when any of its units is`() =
        runTest {
            val repo = FakeReminderRepository()
            val stuck = reminder(id = ReminderId("r-stuck"), taskId = TaskId("t1"))
            val clean = reminder(id = ReminderId("r-clean"), taskId = TaskId("t1"))
            repo.seed(stuck, clean)
            val runner =
                ScriptedRunner { argv ->
                    when {
                        argv.isStop() && argv.any { it.contains("r-stuck") } -> 1
                        argv.isStop() -> 0
                        argv.isProbe() && argv.any { it.contains("r-stuck") } -> 0
                        else -> 3 // the clean unit is confirmed stopped
                    }
                }

            val outcome =
                scheduler(runner, repo = repo).cancelByTask(TaskId("t1"), TestUsers.DEFAULT)

            assertTrue(
                outcome is ReminderCancelOutcome.Unconfirmed,
                "one unconfirmed unit makes the whole cancellation unconfirmed; got $outcome",
            )
        }

    /**
     * Every unit confirmed stopped is a confirmed cancellation.
     */
    @Test
    fun `cancelling a task whose units are all gone is a success`() =
        runTest {
            val repo = FakeReminderRepository()
            repo.seed(reminder(id = ReminderId("r1"), taskId = TaskId("t1")))
            val runner =
                ScriptedRunner { argv ->
                    if (argv.isStop()) 5 else 4 // nothing to stop, and no such unit
                }

            val outcome =
                scheduler(runner, repo = repo).cancelByTask(TaskId("t1"), TestUsers.DEFAULT)

            assertEquals(ReminderCancelOutcome.Cancelled, outcome)
        }

    /**
     * A unit armed while notifications worked must still be stoppable after they broke.
     *
     * The arming capability is a conjunction — a timer and a notification — but the
     * cancellation depends on only one of them. A notifier that stopped working (the
     * session bus went away) must not make the app unable to cancel the timers it
     * already armed; that would leave alarms running for reminders the user removed.
     */
    @Test
    fun `a unit is still stopped when the notifier stopped working`() =
        runTest {
            val runner = ScriptedRunner { 0 }
            val r = reminder()

            val outcome =
                scheduler(
                    runner,
                    notifier = FakeNotifier(supported = false),
                ).cancel(r.id, r.userId)

            assertEquals(ReminderCancelOutcome.Cancelled, outcome)
            assertEquals(
                2,
                runner.calls.size,
                "the unit must be stopped even though the host can no longer deliver a notification",
            )
        }

    /**
     * A host without the systemd binaries cannot answer for its units.
     *
     * The binaries are missing — but the *manager* that holds the units this app armed
     * earlier may still be running, and the unit it holds may still be armed. Nothing was
     * asked and nothing was found, so the cancellation is **not confirmed**: reporting it
     * as cancelled would be a claim nobody checked.
     *
     * This is the case the old code got wrong: it answered `Cancelled` without sending a
     * single command, and the caller went on believing the alarm was gone.
     */
    @Test
    fun `a host without the systemd binaries reports an unconfirmed cancellation`() =
        runTest {
            val runner = ScriptedRunner { 0 }
            val r = reminder()

            val outcome =
                scheduler(runner, systemdInstalled = false).cancel(r.id, r.userId)

            assertTrue(
                outcome is ReminderCancelOutcome.Unconfirmed,
                "a host that cannot be asked cannot confirm a cancellation; got $outcome",
            )
            assertTrue(
                runner.calls.isEmpty(),
                "an unsupported host must not shell out at all, not even to stop nothing",
            )
        }

    /**
     * A manager that is not there is the same unknown state.
     *
     * The binaries are installed, the user manager is gone — the login session ended, or
     * the app runs in a container without one. The unit this app armed while the manager
     * was there may still be armed: the manager that owns it simply does not answer.
     */
    @Test
    fun `an unreachable user manager reports an unconfirmed cancellation`() =
        runTest {
            val runner = ScriptedRunner { 0 }
            val r = reminder()

            val outcome =
                scheduler(runner, managerReachable = false).cancel(r.id, r.userId)

            assertTrue(
                outcome is ReminderCancelOutcome.Unconfirmed,
                "an unreachable manager cannot confirm a cancellation; got $outcome",
            )
            assertTrue(
                runner.calls.isEmpty(),
                "a manager that does not answer must not be shelled out to",
            )
        }

    /**
     * A capability probe that timed out is an unreachable manager, not an absent unit.
     *
     * The probe is a subprocess like any other, and it has a bounded wait of its own. A
     * probe that ran out of time says the same thing as a probe that failed: nobody
     * answered, so nobody knows.
     */
    @Test
    fun `a capability probe that timed out reports an unconfirmed cancellation`() =
        runTest {
            val runner = ScriptedRunner { -1 }
            val r = reminder()
            val scheduler =
                JvmReminderScheduler(
                    clock = FakeClock(),
                    reminderRepo = FakeReminderRepository(),
                    notifier = FakeNotifier(supported = true),
                    sessionBusAddress = "unix:path=/run/user/1000/bus",
                    launcherPath = "/opt/singularity-todo/bin/singularity-todo",
                    runCommand = { argv -> runner.run(argv) },
                    hostCapability =
                        SystemdHostCapability(
                            installed = { true },
                            // The probe answers the same way the platform does: only a
                            // zero exit means the manager answered.
                            managerReachable = {
                                runner.run(listOf("systemctl", "--user", "show-environment")) == 0
                            },
                        ),
                )

            val outcome = scheduler.cancel(r.id, r.userId)

            assertTrue(
                outcome is ReminderCancelOutcome.Unconfirmed,
                "a timed-out probe cannot confirm a cancellation; got $outcome",
            )
            assertTrue(
                runner.calls.none { it.isStop() || it.isProbe() },
                "no unit command may be sent while the manager is unknown; calls=${runner.calls}",
            )
        }

    /**
     * The same rule for a whole task: its units are unknown, not confirmed gone.
     */
    @Test
    fun `cancelling a task without a reachable manager is unconfirmed`() =
        runTest {
            val runner = ScriptedRunner { 0 }
            val repo = FakeReminderRepository()
            repo.seed(reminder(id = ReminderId("r1"), taskId = TaskId("t1")))

            val outcome =
                scheduler(runner, managerReachable = false, repo = repo)
                    .cancelByTask(TaskId("t1"), TestUsers.DEFAULT)

            assertTrue(
                outcome is ReminderCancelOutcome.Unconfirmed,
                "the units of a task are unknown without a manager; got $outcome",
            )
            assertTrue(
                runner.calls.isEmpty(),
                "no unit command may be sent while the manager is unknown; calls=${runner.calls}",
            )
        }

    /**
     * Cancelling again is still a confirmed cancellation.
     *
     * The unit was confirmed gone, so the second attempt finds the same state and
     * answers the same way: an idempotent success, not an unknown one.
     */
    @Test
    fun `cancelling a unit that is gone again is still a confirmed cancellation`() =
        runTest {
            val runner =
                ScriptedRunner { argv ->
                    if (argv.isStop()) 5 else 4 // nothing to stop, and no such unit
                }
            val r = reminder()
            val scheduler = scheduler(runner)

            assertEquals(ReminderCancelOutcome.Cancelled, scheduler.cancel(r.id, r.userId))
            assertEquals(
                ReminderCancelOutcome.Cancelled,
                scheduler.cancel(r.id, r.userId),
                "a confirmed absence stays confirmed when the cancellation is repeated",
            )
        }
}
