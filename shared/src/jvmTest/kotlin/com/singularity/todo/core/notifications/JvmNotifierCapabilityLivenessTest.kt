package com.singularity.todo.core.notifications

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The notifier's capability must describe the host **now**, not the host as it was when
 * the app started.
 *
 * ## The defect this pins
 *
 * The capability was measured once and remembered for the lifetime of the process. The
 * two facts it is made of do not have that lifetime:
 *
 * - the `notify-send` **binary** is installed on the host, and stays installed — an
 *   immutable fact, worth measuring once;
 * - the **session bus** belongs to the running session. The user logs out and it is gone;
 *   the user logs in again and it is back.
 *
 * Caching the pair froze the answer at the state of the environment at startup, and both
 * directions of that freeze were wrong:
 *
 * - a host that *gained* a bus kept reporting that it could not show notifications until
 *   the app was restarted, so every reminder it owned was refused at the capability gate;
 * - a host that *lost* its bus kept reporting that it could, and the delivery attempt
 *   that followed had nothing to talk to.
 *
 * ## What is asserted here
 *
 * The mutable half is read at every check, and the immutable half is not re-measured —
 * the point of splitting them is that the second is not paid for on every check.
 */
@Tag("fast")
class JvmNotifierCapabilityLivenessTest {
    /** Records the argv it was handed and answers with the exit code the scenario needs. */
    private class RecordingRunner(private val exit: Int = 0) {
        val calls = mutableListOf<List<String>>()

        fun run(argv: List<String>): Int {
            calls += argv
            return exit
        }
    }

    /** A notifier whose host is declared by the caller, half by half. */
    private fun notifier(
        runner: RecordingRunner = RecordingRunner(),
        binaryInstalled: () -> Boolean = { true },
        busReachable: () -> Boolean = { true },
    ) = JvmNotifier(
        // The production dispatcher is left alone: these tests are about the
        // capability, not about threads, and `post` waits for the command anyway.
        runCommand = { argv -> runner.run(argv) },
        notifySendInstalled = binaryInstalled,
        sessionBusReachable = busReachable,
    )

    /**
     * A session bus that appears is a host that can show notifications.
     *
     * The user logged in after the app was started: the bus is there now, so the app must
     * be able to show a notification now. A cached answer keeps the app refusing to arm
     * reminders for the whole session of that user.
     */
    @Test
    fun `a session bus that appears is seen`() {
        var busReachable = false
        val notifier = notifier(busReachable = { busReachable })

        assertFalse(
            notifier.isSupported,
            "a host without a session bus cannot show a notification",
        )

        busReachable = true

        assertTrue(
            notifier.isSupported,
            "the session bus that appeared must be seen; a cached answer keeps the app " +
                "refusing reminders until it is restarted",
        )
    }

    /**
     * A session bus that goes away is a host that cannot show notifications.
     *
     * The user logged out: the bus is gone, so a reminder that fires now would have
     * nothing to talk to. Reporting that the host can still show notifications sends the
     * delivery into a bus that is not there.
     */
    @Test
    fun `a session bus that disappears is seen`() {
        var busReachable = true
        val notifier = notifier(busReachable = { busReachable })

        assertTrue(notifier.isSupported, "a host with a session bus can show a notification")

        busReachable = false

        assertFalse(
            notifier.isSupported,
            "the session bus that disappeared must be seen; a cached answer claims a " +
                "delivery to a bus that is not there",
        )
    }

    /**
     * The immutable half is measured once, and the mutable half at every check.
     *
     * The binary check shells out, so paying for it on every check would be a subprocess
     * per capability read — and it buys nothing, because an installed binary does not
     * uninstall itself. The bus check is a `exists()` on a socket, and it is the half that
     * can change, so it is the half that is asked about again.
     */
    @Test
    fun `the immutable half is measured once and the mutable half at every check`() {
        var binaryProbes = 0
        var busProbes = 0
        val notifier =
            notifier(
                binaryInstalled = {
                    binaryProbes += 1
                    true
                },
                busReachable = {
                    busProbes += 1
                    true
                },
            )

        repeat(5) { notifier.isSupported }

        assertEquals(
            1,
            binaryProbes,
            "the installed binary is measured once: it cannot change while the app runs",
        )
        assertEquals(
            5,
            busProbes,
            "the session bus belongs to the running session and is asked about every time",
        )
    }

    /**
     * A bus that vanished must not turn a delivery into a silent success.
     *
     * The attempt is still made — the binary is there, and `notify-send`'s exit code is
     * the honest answer about a bus that is gone. What must not happen is a quiet return:
     * the caller would read it as a delivered notification, retire the one-shot reminder
     * row, and the reminder would be gone without ever having been shown.
     */
    @Test
    fun `a vanished bus is a reported failure, not a silent success`() {
        val runner = RecordingRunner(exit = 1)
        val notifier = notifier(runner = runner, busReachable = { false })

        assertFailsWith<IllegalStateException> {
            notifier.post(tag = "t", title = "x", body = "y", viewId = null)
        }
        assertEquals(
            1,
            runner.calls.size,
            "the attempt must be made and its failure reported: a silent return would " +
                "retire a reminder row nobody ever saw",
        )
    }

    /**
     * A host without the binary is a host that can never attempt a delivery.
     *
     * The bus is not consulted for this decision: the binary decides whether there is
     * anything to run at all, and nothing is.
     */
    @Test
    fun `a host without the binary attempts nothing, whatever the bus says`() {
        val runner = RecordingRunner()
        val notifier = notifier(runner = runner, binaryInstalled = { false })

        notifier.post(tag = "t", title = "x", body = "y", viewId = null)

        assertTrue(
            runner.calls.isEmpty(),
            "a host without notify-send must not shell out and hope",
        )
    }
}
