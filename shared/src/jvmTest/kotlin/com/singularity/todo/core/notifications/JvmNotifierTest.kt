package com.singularity.todo.core.notifications

import com.singularity.todo.test.helpers.binaryIsOnPath
import com.singularity.todo.test.helpers.commandSucceeds
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Tag
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The Desktop notifier's two interesting properties: what it does with user text, and
 * what it claims about the host.
 *
 * ## Why the host is injected rather than probed
 *
 * `JvmNotifier` shells out to `notify-send --version` to decide `isSupported`, which is
 * right in production and wrong in a test: it makes the first assertion of this class
 * depend on whether the machine running the build happens to have libnotify installed.
 * The host capability is therefore a constructor parameter, so a test declares the host
 * it means rather than inheriting one. That is the same reasoning that put
 * `userSystemdAvailable` on `JvmReminderScheduler` and that the deleted `NotificationPort`
 * got wrong in the opposite direction, by asserting a constant nobody had measured.
 */
@Tag("fast")
class JvmNotifierTest {
    /**
     * Enough fresh probes that a race cannot pass.
     *
     * Measured on the broken implementation: a single probe answered `false` about four
     * times in five.
     */
    private companion object {
        const val PROBE_RUNS = 12
    }

    /**
     * Whether this host advertises a session bus, computed independently of the
     * production probe.
     *
     * The second implementation of the same rule, on purpose: the defect this guards
     * against lives in the production probe, and an oracle written with the production
     * helper would agree with its own bug.
     */
    private fun hostHasSessionBus(): Boolean {
        val address = System.getenv("DBUS_SESSION_BUS_ADDRESS")
        if (!address.isNullOrBlank()) {
            val path =
                address
                    .split(':')
                    .firstOrNull { it.startsWith("path=") }
                    ?.removePrefix("path=")
            return path?.let { File(it).exists() } ?: true
        }
        val dir = System.getenv("XDG_RUNTIME_DIR")?.takeIf { it.isNotBlank() } ?: return false
        return File(dir, "bus").exists()
    }

    /** Records the argv it was handed, so the assertion is on the arguments, not the effect. */
    private class RecordingRunner {
        val calls = mutableListOf<List<String>>()

        suspend fun run(argv: List<String>): Int {
            calls += argv
            return 0
        }
    }

    private fun notifier(
        runner: RecordingRunner,
        binaryInstalled: Boolean = true,
        busReachable: Boolean = true,
    ) = JvmNotifier(
        runCommand = { argv -> runner.run(argv) },
        // Unconfined so the command body runs inline in tests that do not need real threads.
        ioContext = Dispatchers.Unconfined,
        // The two halves of the capability, injected separately because they have
        // different lifetimes: the binary is installed for the lifetime of the host, the
        // session bus belongs to the running session.
        notifySendInstalled = { binaryInstalled },
        sessionBusReachable = { busReachable },
    )

    @Test
    fun `the host decides support, and it is not a constant`() {
        assertTrue(notifier(RecordingRunner()).isSupported)
        assertFalse(
            notifier(RecordingRunner(), binaryInstalled = false).isSupported,
            "a host without notify-send must not claim it can show notifications",
        )
        assertFalse(
            notifier(RecordingRunner(), busReachable = false).isSupported,
            "a host whose session bus is gone must not claim it can show notifications",
        )
    }

    @Test
    fun `post waits for notify-send completion and reports nonzero exit`() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val notifier =
            JvmNotifier(
                runCommand = { _ ->
                    started.countDown()
                    release.await(2, TimeUnit.SECONDS)
                    finished.countDown()
                    7
                },
                // Unconfined, not Dispatchers.IO: the real-thread coordination this test needs is
                // the explicit worker Thread below plus the latches, and Unconfined runs the
                // blocking command on that worker. An IO pool dispatcher is the production
                // default, but hardcoding it here is the un-injected dispatcher detekt flags.
                ioContext = Dispatchers.Unconfined,
                notifySendInstalled = { true },
                sessionBusReachable = { true },
            )

        val worker =
            Thread {
                assertFailsWith<IllegalStateException> {
                    notifier.post(tag = "reminder:u1:r1", title = "t", body = "b", viewId = null)
                }
            }
        worker.start()

        assertTrue(started.await(2, TimeUnit.SECONDS), "notify-send must be started")
        assertFalse(finished.await(100, TimeUnit.MILLISECONDS), "post must not return before notify-send exits")
        release.countDown()
        worker.join(2000)
        assertFalse(worker.isAlive, "post must return after notify-send exits")
        assertTrue(finished.await(2, TimeUnit.SECONDS))
    }

    /**
     * The load-bearing assertion.
     *
     * If this ever became a joined string, a task titled `; rm -rf ~` would execute. The
     * single-element-per-argument shape is what makes that impossible.
     */
    @Test
    fun `title and body stay separate arguments even when they contain shell syntax`() {
        val runner = RecordingRunner()

        notifier(runner).post(
            tag = "reminder:u1:r1",
            title = "Reminder: '; rm -rf ~ ' \" \$(whoami)",
            body = "a body with spaces & ; | and 'quotes'",
        )

        assertEquals(
            listOf(
                "notify-send",
                "--app-name=Singularity",
                "Reminder: '; rm -rf ~ ' \" \$(whoami)",
                "a body with spaces & ; | and 'quotes'",
            ),
            runner.calls.single(),
            "every user-authored value must arrive as one argv element, unmodified",
        )
    }

    @Test
    fun `nothing is posted when the host cannot attempt a delivery`() {
        val runner = RecordingRunner()

        // The binary is missing: nothing can ever be attempted on this host, so there is
        // nothing to run. The session bus is not consulted here — a bus that vanished is
        // `notify-send`'s business, and its exit code is the honest answer about it.
        notifier(runner, binaryInstalled = false)
            .post(tag = "t", title = "x", body = "y", viewId = null)

        assertTrue(
            runner.calls.isEmpty(),
            "an unsupported platform must not shell out and hope",
        )
    }

    @Test
    fun `nonzero notify-send exit is reported as failure`() {
        val runner = RecordingRunner()
        val notifier =
            JvmNotifier(
                runCommand = {
                    runner.run(it)
                    1
                },
                ioContext = Dispatchers.Unconfined,
                notifySendInstalled = { true },
                sessionBusReachable = { true },
            )

        val error =
            assertFailsWith<IllegalStateException> {
                notifier.post(tag = "t", title = "x", body = "y", viewId = null)
            }
        assertTrue(error.message?.contains("notify-send exited 1") == true)
        assertEquals(1, runner.calls.size)
    }

    /**
     * A timed-out or interrupted `notify-send` is the `-1` sentinel the bounded host runner
     * returns after destroying the child. It is a delivery failure, never a success: post()
     * must throw so ReminderDelivery keeps the one-shot row instead of retiring it. The
     * runner returns the sentinel directly — no hung process, sleep or real notification.
     */
    @Test
    fun `a timed-out notify-send sentinel is reported as delivery failure`() {
        val runner = RecordingRunner()
        val notifier =
            JvmNotifier(
                runCommand = {
                    runner.run(it)
                    -1
                },
                ioContext = Dispatchers.Unconfined,
                notifySendInstalled = { true },
                sessionBusReachable = { true },
            )

        val error =
            assertFailsWith<IllegalStateException> {
                notifier.post(tag = "t", title = "x", body = "y", viewId = null)
            }
        assertTrue(
            error.message?.contains("notify-send exited -1") == true,
            "a timeout/interrupt code must be reported as non-delivery, got: ${error.message}",
        )
        assertEquals(1, runner.calls.size)
    }

    /**
     * The real probe must not wobble between calls.
     *
     * Built with no injection at all. Repeated, because the defect it guards against — a
     * parent that races the child's output instead of waiting for it — is intermittent by
     * nature, and one call would hide that.
     *
     * **What this test does not catch**, verified by sabotaging the runner back to its
     * broken form: when the parent closes the child's streams, this host answers `false`
     * *consistently*, so `distinct().size == 1` passes and this test stays green while the
     * capability is wrong. The systematic failure is caught by
     * `the real probe agrees with the host's lookup of notify-send`, and by
     * `SubprocessTest`.
     * Kept because a flaky answer is its own bug, but it is not the guard for this one.
     */
    @Test
    fun `the real capability probe is stable across repeated fresh instances`() {
        val answers =
            (1..PROBE_RUNS).map {
                JvmNotifier().isSupported
            }

        assertEquals(
            1,
            answers.distinct().size,
            "the probe answered $answers. A spread means the parent is racing the child's " +
                "output rather than waiting for it, and every false answer here disables " +
                "reminders for the whole machine",
        )
    }

    /**
     * The probe must agree with the host it is talking about.
     *
     * "On `PATH`" is not the same claim as "answers": a CI runner can have the
     * `notify-send` file installed and still fail to load it (no display, no
     * session bus, a missing shared library), and the production probe correctly
     * reports that host as unsupported. So the expectation is the conjunction —
     * the binary is on `PATH` **and** an independent `--version` run exits 0 —
     * while the probe is the code under test.
     *
     * The oracle is deliberately a second implementation (`ProcessBuilder` here,
     * `Subprocess.runQuietly` in production): the defect this guards against is in
     * the production helper, and an assertion written with that helper would agree
     * with its own bug.
     *
     * No `assumeTrue` skip: the expected value is computed on every host, so both
     * branches (`false == false` on a broken or absent binary, `true == true` on a
     * working one) hold everywhere.
     */
    @Test
    fun `the real probe agrees with the host's notify-send and session bus`() {
        val expected = binaryIsOnPath("notify-send") && commandSucceeds("notify-send", "--version")
        val probed = JvmNotifier().isSupported
        val expectedWithBus = expected && hostHasSessionBus()

        assertEquals(
            expectedWithBus,
            probed,
            "the probe answered $probed and the host answered $expectedWithBus " +
                "(binary=$expected, sessionBus=${hostHasSessionBus()}). The lookup asks " +
                "whether notify-send is on this host's PATH; this test also asks whether " +
                "an independent `notify-send --version` exits 0 and whether the session " +
                "bus socket is there. A disagreement means the probe claims a host the host " +
                "itself does not provide.",
        )
    }

    /**
     * The bus is the half the binary alone cannot prove.
     *
     * A host with `notify-send` and no session bus is a host where the command runs and
     * delivers nothing — the exact case that made a reminder fire invisibly while every
     * exit code said it worked. The probe must not call that host capable, and it must
     * not go the other way either: a bus whose transport cannot be inspected is
     * unverifiable, not absent.
     */
    @Test
    fun `the capability needs the binary and the bus together`() {
        assertFalse(
            probeNotifySend(binaryCheck = { true }, busCheck = { false }),
            "a binary without a session bus cannot deliver anything",
        )
        assertFalse(
            probeNotifySend(binaryCheck = { false }, busCheck = { true }),
            "a bus without notify-send cannot deliver anything",
        )
        assertTrue(
            probeNotifySend(binaryCheck = { true }, busCheck = { true }),
            "both halves present means a delivery can be attempted",
        )
    }

    /**
     * The bus probe answers three different questions, and conflating them is the defect.
     *
     * A host that advertises no bus at all is not capable. A host whose socket is there
     * is. A host whose address names a transport this probe cannot inspect (an abstract
     * socket) is *unverifiable*, which is not the same as absent: failing closed there
     * would disable reminders on a host whose bus works.
     */
    @Test
    fun `the session bus probe distinguishes absent, present and unverifiable`() {
        val runtimeDir = Files.createTempDirectory("singularity-bus-probe").toFile()
        val socket = File(runtimeDir, "bus")

        assertFalse(
            sessionBusAvailable(busAddress = null, runtimeDir = null),
            "a host that advertises no session bus cannot deliver a notification",
        )
        assertFalse(
            sessionBusAvailable(busAddress = null, runtimeDir = runtimeDir.path),
            "a runtime directory without a bus socket has no session bus",
        )
        assertFalse(
            sessionBusAvailable(busAddress = "unix:path=${socket.path}", runtimeDir = null),
            "an address whose socket is not there is an absent bus",
        )

        socket.createNewFile()
        assertTrue(
            sessionBusAvailable(busAddress = "unix:path=${socket.path}", runtimeDir = null),
            "an address whose socket is there is a bus this app can reach",
        )
        assertTrue(
            sessionBusAvailable(busAddress = null, runtimeDir = runtimeDir.path),
            "the bus socket in the runtime directory is the same bus",
        )
        assertTrue(
            sessionBusAvailable(busAddress = "unix:abstract=/tmp/dbus-singularity-test", runtimeDir = null),
            "an address whose transport cannot be inspected is unverifiable, not absent",
        )
    }

    /**
     * The lookup must be able to say "no".
     *
     * A detector that always answers `true` agrees with a probe that always answers
     * `true`, and the agreement above would be worth nothing. So the same lookup is
     * asked about a name no host has.
     */
    @Test
    fun `the lookup is not vacuous - a binary no host has is not found`() {
        assertFalse(
            binaryIsOnPath("notify-send-that-no-host-has"),
            "the lookup found a binary that does not exist, so it cannot be trusted to " +
                "say whether notify-send is on this host",
        )
    }

    /**
     * The argv carries no replacement option.
     *
     * `notify-send` replaces a notification by `--replace-id` (`-r`), and that argument is a
     * **numeric id the notification daemon issued**. The tag this port hands over is a
     * string like `reminder:u1:abc`, so it is not a valid id: passing it made `notify-send`
     * exit non-zero, and every Desktop reminder was reported as undelivered. There is no
     * `--replace` option to fall back on either.
     *
     * The notification is therefore a plain one. Two deliveries show two notifications,
     * which is what two deliveries are.
     */
    @Test
    fun `no replacement option is passed to notify-send`() {
        val runner = RecordingRunner()

        notifier(runner).post(tag = "reminder:u1:abc", title = "t", body = "b")

        val argv = runner.calls.single()
        assertEquals(
            listOf("notify-send", "--app-name=Singularity", "t", "b"),
            argv,
            "the notification is a plain one; a tag is not a daemon-issued id",
        )
        assertTrue(
            argv.none { it.startsWith("--replace") || it == "-r" },
            "no replacement option may reach notify-send, got $argv",
        )
        assertTrue(
            argv.none { it.contains("reminder:u1:abc") },
            "the tag is not a notification id and must not be passed as one, got $argv",
        )
    }
}
