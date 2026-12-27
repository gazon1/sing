package com.singularity.todo.core.work

import co.touchlab.kermit.Logger
import kotlinx.coroutines.runBlocking

/**
 * Closes the desktop background scheduler when the process is on its way out.
 *
 * ## Why the scheduler needs a shutdown at all
 *
 * The scheduler holds the durable backend's ownership lease on the application's
 * database: one engine owns the scheduler tables, and a second owner is refused. The
 * lease is released when the scheduler is closed — a close that only happened in the
 * tests would leave the lease to expire after every restart, and a desktop that restarts
 * faster than that would find a database it does not own and schedule nothing while
 * looking perfectly healthy.
 *
 * So the close belongs to the shutdown of the application. It is not a test-only method
 * and it is not optional.
 *
 * ## Why a shutdown hook and not a window listener
 *
 * The desktop leaves in more than one way — the window's close button, the window
 * manager's close, a failure that ends the process — and a hook covers all of them,
 * because the JVM runs the hooks on the way out whatever caused it. The tool-server mode
 * installs its own hook for the same reason.
 *
 * ## What the hook does *not* do
 *
 * It does not close the Koin graph and it does not close the database. The scheduler's
 * own close needs the database — the lease is released *in* it — so the database has to
 * outlive the scheduler. The application owns the database and closes it in its own
 * order; this hook only gives the lease back.
 *
 * ## Why the port and not the concrete type
 *
 * The hook takes the [BackgroundWorkScheduler] the graph binds, because that is the one
 * name the graph has: a second binding under the concrete type would be a second name for
 * the same object, and the desktop's parity guard between the production graph and the
 * test graph would then ask the test graph for a definition it has no reason to have.
 * Only the desktop implementation owns a lease, so only it can be closed here — a
 * scheduler that is not the desktop one has nothing to release.
 */
@Suppress("NoRunBlocking") // a shutdown hook has to block: the JVM is leaving
fun installBackgroundSchedulerShutdownHook(scheduler: BackgroundWorkScheduler) {
    val closeable =
        scheduler as? KmpWorkManagerBackgroundWorkScheduler ?: run {
            Logger.withTag("bg-scheduler").e { "the bound scheduler is not the desktop one; no lease to release" }
            return
        }
    Runtime.getRuntime().addShutdownHook(
        Thread {
            runBlocking {
                runCatching { closeable.close() }.onFailure { failure ->
                    Logger.withTag("bg-scheduler").e(failure) { "the background scheduler did not close cleanly" }
                }
            }
        },
    )
}
