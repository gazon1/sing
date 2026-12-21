package com.singularity.todo.feature.reminders

import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotifier
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.TestUsers
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The Desktop scheduling capability must describe the host **now**, not the host as it
 * was when the app started.
 *
 * ## The defect this pins
 *
 * The capability was measured once and remembered. The two facts it is made of do not
 * have that lifetime:
 *
 * - the systemd **binaries** are installed on the host, and stay installed — an
 *   immutable fact, worth measuring once;
 * - the **`systemd --user` manager** belongs to the login session. It is gone when the
 *   user logs out and it is back when they log in again.
 *
 * The cached answer froze the capability at the state of the environment at startup, and
 * the worst of it was the cancellation: a host whose manager came back kept the cached
 * "no manager" answer, so a cancellation returned *cancelled* without ever addressing
 * the manager that was there — a claim about a unit that was still armed, made without
 * asking anyone.
 *
 * ## What is asserted here
 *
 * The mutable half is read at every check, the immutable half is not re-measured, and a
 * cancellation that meets a live manager actually stops the unit.
 */
@Tag("fast")
class JvmReminderSchedulerCapabilityLivenessTest {
    /** Records the argv it was handed and answers with the exit code the scenario needs. */
    private class RecordingRunner(private val exit: Int = 0) {
        val calls = mutableListOf<List<String>>()

        fun run(argv: List<String>): Int {
            calls += argv
            return exit
        }
    }

    /** A scheduler whose host is declared by the caller, half by half. */
    private fun scheduler(
        runner: RecordingRunner = RecordingRunner(),
        systemdInstalled: () -> Boolean = { true },
        managerReachable: () -> Boolean = { true },
    ) = JvmReminderScheduler(
        clock = FakeClock(),
        reminderRepo = FakeReminderRepository(),
        notifier = FakeNotifier(supported = true),
        sessionBusAddress = "unix:path=/run/user/1000/bus",
        launcherPath = "/opt/singularity-todo/bin/singularity-todo",
        runCommand = { argv -> runner.run(argv) },
        hostCapability =
            SystemdHostCapability(
                installed = systemdInstalled,
                managerReachable = managerReachable,
            ),
    )

    /**
     * A user manager that comes back is a host that can arm timers again.
     *
     * The user logged in again after the app was running. The manager is there now, so the
     * app must be able to arm a reminder now; a cached answer keeps the app refusing
     * reminders for the rest of that session.
     */
    @Test
    fun `a user manager that comes back is seen`() {
        var managerUp = false
        val scheduler = scheduler(managerReachable = { managerUp })

        assertFalse(
            scheduler.isSupported,
            "a host without a user manager cannot arm a timer",
        )

        managerUp = true

        assertTrue(
            scheduler.isSupported,
            "the user manager that came back must be seen; a cached answer keeps the app " +
                "refusing reminders until it is restarted",
        )
    }

    /**
     * A user manager that goes away is a host that cannot arm timers.
     *
     * The user logged out: the manager is gone, so a timer cannot be armed. Reporting that
     * it can sends `systemd-run` at a manager that is not there.
     */
    @Test
    fun `a user manager that disappears is seen`() {
        var managerUp = true
        val scheduler = scheduler(managerReachable = { managerUp })

        assertTrue(scheduler.isSupported, "a host with a user manager can arm a timer")

        managerUp = false

        assertFalse(
            scheduler.isSupported,
            "the user manager that disappeared must be seen; a cached answer claims a host " +
                "that cannot arm anything",
        )
    }

    /**
     * A cancellation must not report success from a stale capability.
     *
     * The manager was away when the app started, so the app cached "no manager" — and a
     * cancellation on that answer returned *cancelled* without addressing anything. The
     * manager is back now: the unit this app armed earlier is still armed, and stopping it
     * is the whole point of the call.
     */
    @Test
    fun `a cancellation stops the unit when the user manager came back`() =
        runTest {
            var managerUp = false
            val runner = RecordingRunner()
            val scheduler = scheduler(runner = runner, managerReachable = { managerUp })

            assertFalse(scheduler.isSupported, "harness: no manager yet")

            managerUp = true

            val outcome = scheduler.cancel(ReminderId("r1"), TestUsers.DEFAULT)

            assertEquals(
                ReminderCancelOutcome.Cancelled,
                outcome,
                "the unit was stopped, so the cancellation is confirmed",
            )
            val unit = unitName(TestUsers.DEFAULT, ReminderId("r1"))
            assertTrue(
                runner.calls.contains(listOf("systemctl", "--user", "stop", "$unit.timer")),
                "the manager that came back must be addressed: a cancellation that answered " +
                    "from a stale capability would leave the unit armed. calls=${runner.calls}",
            )
        }

    /**
     * The immutable half is measured once, and the mutable half at every check.
     *
     * The binary check shells out, so paying for it on every check would be a subprocess
     * per capability read — and it buys nothing, because an installed binary does not
     * uninstall itself. The manager check is the half that can change, so it is the half
     * that is asked about again.
     */
    @Test
    fun `the immutable half is measured once and the mutable half at every check`() {
        var binaryProbes = 0
        var managerProbes = 0
        val scheduler =
            scheduler(
                systemdInstalled = {
                    binaryProbes += 1
                    true
                },
                managerReachable = {
                    managerProbes += 1
                    true
                },
            )

        repeat(5) { scheduler.isSupported }

        assertEquals(
            1,
            binaryProbes,
            "the installed binary is measured once: it cannot change while the app runs",
        )
        assertEquals(
            5,
            managerProbes,
            "the user manager belongs to the login session and is asked about every time",
        )
    }
}
