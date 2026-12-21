package com.singularity.todo.core.notifications

import com.singularity.todo.core.process.Subprocess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.CoroutineContext

/**
 * Desktop notifications through `notify-send(1)`.
 *
 * ## Why `notify-send` and not a D-Bus call
 *
 * `notify-send` is the supported frontend of the desktop notification daemon, it is part
 * of a base install, and it handles the daemon handshake. A raw `org.freedesktop.Notifications`
 * call would mean resolving the bus and the interface by hand for no behavioural gain.
 *
 * ## What `isSupported` claims, and what it does not
 *
 * This class is constructed on a machine that may have no `notify-send` (a container, a
 * CI runner, an SSH session without a display) and a session bus that exists but has no
 * notification daemon. In both cases `notify-send` fails or hangs. A constant `true`
 * would put that knowledge in every caller instead of in the one place that can measure
 * it, which is exactly the mistake `NotificationPort` made in the opposite direction.
 *
 * So the flag is measured, and the measurement is deliberately narrow:
 *
 * | Fact | How it is measured | Can it be false later? |
 * |---|---|---|
 * | `notify-send` exists and runs | `notify-send --version` exits 0 | no |
 * | a session bus is advertised | the bus socket exists (or the address names a transport that cannot be inspected) | yes |
 * | a notification daemon answers that bus | **not measured** | yes |
 *
 * The third row is the honest limit of this contract. Checking it would mean talking to
 * the bus — a `gdbus`/`busctl` dependency this repository does not have and is not going to
 * grow for a capability probe — or a trial notification, which would put a visible
 * notification on the user's screen as the price of asking whether notifications work.
 *
 * So the contract is **best effort, and observable**: `isSupported` says a notification
 * *can be attempted* on this host, not that one *will appear*. The attempt itself is the
 * proof, and it is reported: [post] raises when `notify-send` fails, the caller turns that
 * into a failed delivery, and a one-shot reminder row is **kept** rather than retired.
 * A reminder that could not be shown stays in the database as a row the user still owns,
 * instead of being silently deleted on the strength of an exit code nobody checked.
 *
 * ## The scheduling capability is a different question
 *
 * Whether a *timer* can be armed is answered by `ReminderScheduler.isSupported`, and the
 * two facts are read separately on purpose. A host can arm a timer and display nothing,
 * and a host can display notifications and schedule nothing; collapsing the two into one
 * flag hides which half is missing.
 *
 * ## Which half is measured when
 *
 * The two facts above have different lifetimes, and measuring them the same way is what
 * made this class wrong twice:
 *
 * - the **binary** is installed on this host, and an installed binary stays installed.
 *   It is measured **once**, lazily, and remembered;
 * - the **session bus** is a property of the *running session*. The user logs out and the
 *   bus is gone; the user logs in again and it is back. It is measured **at every check**.
 *
 * A single cached answer for the pair froze the capability at whatever the environment
 * happened to be when the app started: a host whose session bus appeared later kept
 * reporting that it could not show notifications until the app was restarted, and a host
 * whose session went away kept reporting that it could — and then every delivery attempt
 * failed with nothing to show for it. The two halves are therefore measured separately:
 * the immutable one once, the mutable one as often as it is asked about.
 *
 * The bus check is cheap: the bus is a socket on the filesystem, so asking whether it is
 * there asks the filesystem and nothing else. The binary check shells out to `--version`,
 * which writes to stdout and never touches a bus, so it cannot hang on a headless host
 * the way `notify-send` itself can — and it runs once, not on every check.
 */
class JvmNotifier(
    private val runCommand: suspend (List<String>) -> Int = { argv ->
        Subprocess.runQuietly(argv, Subprocess.HOST_COMMAND_TIMEOUT_MS)
    },
    /** Where the blocking subprocess runs. Injected so a test can run it inline. */
    private val ioContext: CoroutineContext = Dispatchers.IO,
    /**
     * The **immutable** half of the capability: is `notify-send` installed on this host?
     *
     * Measured once and remembered — an installed binary does not uninstall itself while
     * the app runs. Injected so a test can declare a host rather than inherit whatever
     * machine the build happens to run on.
     *
     * Separate from [runCommand] because the probe runs **outside** any coroutine — it is
     * a blocking call reachable from the non-suspending `isSupported` — and routing it
     * through the suspending runner would mean the first assertion of this class depended
     * on whether the developer had `notify-send` installed.
     */
    private val notifySendInstalled: () -> Boolean = ::probeNotifySendBinary,
    /**
     * The **mutable** half of the capability: is a session bus this app can reach
     * advertised *right now*?
     *
     * Read at every check, because the answer belongs to the running session: the bus
     * appears with the session and disappears with it. A cached answer here is what made a
     * host that gained a bus keep reporting that it could not show notifications, and a
     * host that lost one keep reporting that it could.
     */
    private val sessionBusReachable: () -> Boolean = ::sessionBusAvailable,
) : Notifier {
    /** The immutable half, measured once. */
    private val binaryInstalled: Boolean by lazy { notifySendInstalled() }

    /**
     * The capability as it is *now*: the binary (remembered) and the session bus (read
     * afresh).
     */
    override val isSupported: Boolean get() = binaryInstalled && sessionBusReachable()

    /**
     * Shows the notification, or fails loudly.
     *
     * A non-zero exit is raised as an [IllegalStateException] rather than swallowed: the
     * caller has to be able to tell "the notification was shown" from "`notify-send` ran and
     * failed", because only the second one keeps the reminder row alive. Returning normally
     * on a failed delivery would retire the row and lose the reminder without a trace.
     */
    @Suppress("NoRunBlocking")
    override fun post(
        tag: String,
        title: String,
        body: String,
        viewId: String?,
    ) {
        // Only the immutable half is consulted here, deliberately.
        //
        // A host without the binary can never attempt a delivery, so there is nothing to
        // run. The mutable half — the session bus — is *not* consulted: `notify-send`'s
        // exit code is the honest answer about a bus that has gone away, and a silent
        // return would report a delivery that never happened as a delivery that did.
        if (!binaryInstalled) return
        // Desktop fire is a one-shot process: the notification must be delivered (or fail)
        // before the caller treats the reminder as posted. Running the command here makes
        // delivery observable and lets ReminderDelivery keep one-shot rows when notify-send
        // fails.
        val exit =
            runBlocking {
                withContext(ioContext) {
                    runCommand(
                        // `viewId` is ignored: `notify-send` has no tap-through action, so
                        // the deeplink the notification would carry cannot be delivered here.
                        // Recorded as the one field of the port this platform cannot honour.
                        //
                        // `tag` is not passed either, and that is deliberate. `notify-send`'s
                        // replacement option is `--replace-id` (`-r`), and its argument is a
                        // **numeric notification id the daemon issued** — not an arbitrary
                        // string. A string tag is not a valid id, so passing it made the
                        // command fail with a non-zero exit, and every Desktop reminder was
                        // reported as undeliverable. Inventing a number from the tag would
                        // not be the same id either: the daemon's ids are its own, and a
                        // made-up one addresses some other notification (or none).
                        //
                        // So the notification is a plain one. A reminder that fires twice
                        // (a reboot catch-up after a real fire) shows twice, which is the
                        // honest outcome of two deliveries rather than a replacement the
                        // daemon was never asked for.
                        listOf(
                            NOTIFY_SEND_BINARY,
                            "--app-name=Singularity",
                            title,
                            body,
                        ),
                    )
                }
            }
        if (exit != 0) {
            error("notify-send exited $exit; reminder notification $tag was not delivered")
        }
    }
}

/** The frontend that talks to the desktop notification daemon. */
internal const val NOTIFY_SEND_BINARY = "notify-send"

/**
 * Whether this host can *attempt* a notification.
 *
 * `--version` prints and exits; it never contacts a bus, so it cannot hang on a
 * headless host the way `notify-send` itself can. Exit code 0 is the signal — anything
 * else, including a missing binary, means this host cannot be relied on to display
 * anything.
 *
 * The second half is the session bus. `notify-send` needs one; without it the command
 * runs and delivers nothing. The bus is a socket on the filesystem, so asking whether it
 * is there costs one `exists()` and no dependency — the constraint that no D-Bus client
 * may be added for a probe is why this is a file check and not a bus call.
 *
 * The two checks are separate parameters so a test can name the case: a host with the
 * binary and no bus is a different host from a host with a bus and no binary, and only
 * the second one can deliver anything.
 */
internal fun probeNotifySend(
    binaryCheck: () -> Boolean = {
        Subprocess.runQuietly(
            listOf(NOTIFY_SEND_BINARY, "--version"),
            Subprocess.HOST_COMMAND_TIMEOUT_MS,
        ) == 0
    },
    busCheck: () -> Boolean = ::sessionBusAvailable,
): Boolean = binaryCheck() && busCheck()

/**
 * Whether the `notify-send` binary is installed on this host.
 *
 * The **immutable** half of the capability: an installed binary stays installed, so this
 * is measured once and remembered. `--version` prints and exits; it never contacts a bus,
 * so it cannot hang on a headless host the way `notify-send` itself can. Exit code 0 is
 * the signal — anything else, including a missing binary, means this host cannot be
 * relied on to display anything.
 *
 * The mutable half — the session bus — is [sessionBusAvailable], and it is read at every
 * check rather than once.
 */
internal fun probeNotifySendBinary(): Boolean =
    Subprocess.runQuietly(
        listOf(NOTIFY_SEND_BINARY, "--version"),
        Subprocess.HOST_COMMAND_TIMEOUT_MS,
    ) == 0

/** The session bus address, when the environment advertises one. */
internal const val DBUS_SESSION_BUS_ADDRESS_ENV = "DBUS_SESSION_BUS_ADDRESS"

/** The runtime directory that holds the session bus socket on a modern Linux host. */
internal const val XDG_RUNTIME_DIR_ENV = "XDG_RUNTIME_DIR"

/**
 * Whether a session bus this app can reach is advertised on this host.
 *
 * ## What is checked, and why nothing more
 *
 * The bus socket is a file, so its presence is one `exists()` away — no D-Bus client, no
 * new dependency, and no trial notification on the user's screen. What it cannot prove is
 * that a notification daemon is listening on that bus, and this function does not pretend
 * otherwise: a bus without a daemon is a host where the delivery attempt fails and is
 * reported as a failure, not a host that is falsely called capable.
 *
 * ## The three answers, and why each one is the answer it is
 *
 * - **A socket that is there** — the bus exists, so a delivery attempt can reach it.
 * - **A socket that is not there** — no session bus at all: a container, an SSH session
 *   without a graphical session. Nothing can be delivered, so the host is not capable.
 * - **An address whose transport cannot be inspected** (an abstract socket, say) — the bus
 *   may well be running and there is no filesystem path to look at. Unverifiable is not
 *   absent: failing closed here would disable reminders on a host whose bus works, which
 *   is the mirror image of the defect this probe exists to remove.
 */
internal fun sessionBusAvailable(
    busAddress: String? = System.getenv(DBUS_SESSION_BUS_ADDRESS_ENV),
    runtimeDir: String? = System.getenv(XDG_RUNTIME_DIR_ENV),
): Boolean {
    val address = busAddress?.takeIf { it.isNotBlank() }
    if (address != null) {
        val socket = sessionBusSocketPath(address)
        return socket?.let { File(it).exists() } ?: true
    }
    val dir = runtimeDir?.takeIf { it.isNotBlank() } ?: return false
    return File(dir, BUS_SOCKET_NAME).exists()
}

/** The filesystem path of the session bus socket, or null when the address names no path. */
private fun sessionBusSocketPath(busAddress: String): String? =
    busAddress
        .split(':')
        .firstOrNull { it.startsWith("path=") }
        ?.removePrefix("path=")
        ?.takeIf { it.isNotBlank() }

/** The name of the session bus socket inside the runtime directory. */
private const val BUS_SOCKET_NAME = "bus"
