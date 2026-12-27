package com.singularity.todo

import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.window.singleWindowApplication
import androidx.navigation3.runtime.deeplink.DeepLinkRequest
import co.touchlab.kermit.Logger
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.arguments.validate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.singularity.todo.application.profile.ProfileCleanupRecovery
import com.singularity.todo.core.coroutines.createBackgroundScope
import com.singularity.todo.core.coroutines.loggingBackgroundFailureHandler
import com.singularity.todo.core.di.coreLoggingModule
import com.singularity.todo.core.di.domainModule
import com.singularity.todo.core.di.platformModule
import com.singularity.todo.core.di.resolveApplicationRoot
import com.singularity.todo.core.log.initLogging
import com.singularity.todo.core.mcp.McpServerCommandProvider
import com.singularity.todo.core.version.appVersion
import com.singularity.todo.core.work.BackgroundWorkBootstrapper
import com.singularity.todo.feature.auth.AuthLinkSpec
import com.singularity.todo.feature.calendarSync.work.GOOGLE_SYNC_INTERVAL_MINUTES
import com.singularity.todo.feature.calendarSync.work.GoogleSyncPeriodicTrigger
import com.singularity.todo.feature.nav.deeplink.DeepLinkRegistry
import com.singularity.todo.feature.nav.deeplink.DeepLinkTarget
import com.singularity.todo.feature.profile.ProfileBootstrapper
import com.singularity.todo.feature.reminders.JvmReminderFireCommand
import com.singularity.todo.feature.reminders.JvmReminderFireRunner
import com.singularity.todo.feature.reminders.JvmReminderRearm
import com.singularity.todo.feature.reminders.ReminderArming
import com.singularity.todo.feature.reminders.ReminderDelivery
import com.singularity.todo.feature.reminders.ReminderMutationCoordinator
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tasks.domain.usecase.RepairRecurringSeriesUseCase
import com.singularity.todo.mcp.ToolServerKoinStartup
import com.singularity.todo.mcp.runToolServer
import com.singularity.todo.mcp.toolServerModules
import com.singularity.todo.shell.DesktopShortcutDispatch
import com.singularity.todo.shell.LocalDesktopShortcutDispatch
import com.singularity.todo.shell.LocalWindowCloseRequest
import com.singularity.todo.shell.commands.commandShortcut
import com.singularity.todo.shell.handleDesktopQuit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import org.koin.core.Koin
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import java.awt.event.WindowEvent
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

private fun isToolServerMode(args: Array<String>): Boolean =
    args.contains(McpServerCommandProvider.TOOL_SERVER_FLAG) ||
        args.contains("--agent") ||
        args.contains("--screen-inspector") ||
        args.firstOrNull() == "agent" ||
        args.firstOrNull() == "screen-inspector"

/**
 * The composition root of the tool-server mode.
 *
 * The GUI starts its own container further down; the server mode is a different process
 * job and starts the set the server needs. Both are launchers, so neither belongs in the
 * shared library.
 */
private val ToolServerKoin =
    ToolServerKoinStartup { fixedProfileId ->
        startKoin {
            modules(toolServerModules(fixedProfileId))
        }
    }

/**
 * Desktop entry point, and the fire executor a `systemd --user` reminder unit invokes.
 *
 * ## Why this file dispatches on argv
 *
 * A transient systemd unit cannot reach the database, and a reminder's text has to be
 * computed from a fresh read of the task title at fire time. So the unit runs
 * `singularity-todo fire-reminder <id> <userId>` — this binary — and returns from here
 * long before `singleWindowApplication` would initialise AWT or open a window.
 *
 * Reusing the packaged launcher rather than adding a second helper artifact is deliberate:
 * a helper binary is a reminder that silently does not fire on every machine where nobody
 * remembered to install it.
 *
 * `--version` is the same idea for the packaging pipeline: the installed launcher, its
 * bundled runtime and the app jars are only proven to work together if something actually
 * runs the installed binary. A metadata check reads `dpkg -f` and a `rpm -qp`, which stay
 * green on a package whose launcher cannot load a single jar (#664).
 *
 * Every ordinary launch arrives here with no arguments, so the dispatch is a single
 * `parse` returning null, and the GUI path is unchanged.
 */
@Suppress("LongMethod") // composition root: argv dispatch, GUI startup, and the background jobs it owns
fun main(args: Array<String>) {
    // Fire-reminder keeps its argv contract (launcher path at args[0], command located).
    if (args.contains(JvmReminderFireCommand.COMMAND)) {
        val fireRequest = JvmReminderFireCommand.parse(args)
        if (fireRequest == null) {
            System.err.println(
                "Invalid ${JvmReminderFireCommand.COMMAND} invocation: expected " +
                    "'${JvmReminderFireCommand.COMMAND} <reminderId> <userId>'.",
            )
            kotlin.system.exitProcess(2)
        }
        val fireOutcome = fireReminder(fireRequest)
        // A delivery that failed is reported to systemd as a failed unit. Exiting 0 here
        // would say "the reminder fired" for a notification nobody ever saw — the exact
        // lie the delivery outcome exists to prevent. The reminder row is kept either way,
        // so the failure costs the reminder's *delivery*, not the reminder itself. There
        // is no automatic retry on Desktop: the row stays, and it is the user (or a later
        // re-arm) that decides what happens to it.
        if (fireOutcome == ReminderDelivery.Outcome.NoNotifier) {
            kotlin.system.exitProcess(1)
        }
        return
    }

    // The tool/agent server mode is this program asked for a different job. Detect it from
    // raw argv first so its arguments are passed to the dedicated handler and are not
    // rejected by the desktop GUI CLI parser.
    if (isToolServerMode(args)) {
        prepareDataDirectory()
        // The host capability is decided here, where the application's own build is known,
        // and handed to the server; a release build compiled the host out.
        runToolServer(
            args,
            ToolServerKoin,
            inspectorHostCompiledIn = DesktopInspectorHostBuildConfig.INSPECTOR_HOST_ENABLED,
        )
        return
    }

    val launch = DesktopLaunchCli()
    try {
        launch.parse(args.toList())
    } catch (e: com.github.ajalt.clikt.core.PrintHelpMessage) {
        launch.echoFormattedHelp(e)
        return
    } catch (e: com.github.ajalt.clikt.core.PrintMessage) {
        launch.echo(e.message ?: "", err = e.printError)
        kotlin.system.exitProcess(if (e.printError) 2 else 0)
    } catch (e: com.github.ajalt.clikt.core.CliktError) {
        launch.echo(e.message ?: "Invalid arguments.", err = true)
        kotlin.system.exitProcess(2)
    }

    if (launch.version) {
        val version = appVersion()
        println("singularity-todo ${version.name} (${version.code})")
        return
    }

    // The window's shortcut seam.
    //
    // The app-wide shortcuts are read at the window, and not in the Compose
    // tree, because Compose gives a key event to the focus chain: to the node
    // that holds the focus and to its ancestors. A person who has just
    // clicked a task in a list has moved the pointer and not the focus — and
    // "complete *this* task" is asked by exactly that person. The window
    // sees every key, so the window is where the shortcut is read.
    val shortcutDispatch = DesktopShortcutDispatch()

    singleWindowApplication(
        title = "Singularity Todo",
        onPreviewKeyEvent = { event ->
            // The preview handler runs before the Compose tree: a shortcut it
            // claims never reaches the field that is being typed into, and a
            // shortcut it does not claim belongs to whatever is under it.
            val shortcut = event.commandShortcut() ?: return@singleWindowApplication false
            shortcutDispatch.handle(shortcut) || handleDesktopQuit(shortcut)
        },
    ) {
        // Ensure data directory exists
        prepareDataDirectory()

        initLogging(
            isDebug = System.getProperty("singularity.debug") == "true",
            version = appVersion().name,
            logDirectory = resolveApplicationRoot().absolutePath.toPath() / ".singularity-todo" / "logs",
        )
        startKoin {
            modules(desktopAppModules())
        }

        // Seed the default 'Personal' profile on first launch (idempotent). The
        // profile switcher and the saved-view copy-to-profile picker list
        // ProfileRepository rows; without a seeded row both start empty on a
        // fresh install because nothing else writes to the profiles table.
        // Desktop has no crash-reporting backend (JvmCrashReportingPort is a deliberate
        // no-op), so the only sink for an unhandled background failure is the Kermit file
        // log. The policy is still chosen here rather than inherited: a scope with no
        // handler escalates to the platform's uncaught-exception handler.
        createBackgroundScope(loggingBackgroundFailureHandler()).launch {
            ProfileBootstrapper(GlobalContext.get().get()).run()
            // Arm the maintenance jobs (llm_usage retention). This is the same call the
            // Android entry point makes, against the same common class, so both platforms
            // prune on the same schedule instead of drifting apart.
            GlobalContext.get().get<BackgroundWorkBootstrapper>().run()
            // Adopt legacy repeating tasks into series. This ran at every launch on the
            // Android side too; without it a task that carried a rule and no series id —
            // the shape the old one-row roll-forward left behind — would never gain its
            // materialised future.
            GlobalContext
                .get()
                .get<RepairRecurringSeriesUseCase>()
                .invoke()
                .onFailure { error ->
                    Logger.withTag("repair-recurring-series").w(error) { "The recurring-series repair failed" }
                }
            // After the profile is active: the reminder rows are read through the active
            // user. This is the Desktop counterpart to Android's BOOT_COMPLETED catch-up,
            // and without it a transient systemd unit is a one-shot reminder that works
            // exactly once.
            rearmReminders(GlobalContext.get())
        }

        // Google Calendar sync runs on the desktop too — it is network plus Room, with no
        // platform API in it — and this is where the desktop entry point arms it. Unlike the
        // app's own sync, which is started by SyncRunner when the user's auto-sync setting is
        // on, there is no setting behind this one yet, so nothing else would ever arm it.
        // `start` is idempotent and the loop re-reads `isConfigured` each cycle, so a user who
        // connects an account later gets background sync without restarting the app.
        GlobalContext
            .get()
            .get<GoogleSyncPeriodicTrigger>()
            .start(GOOGLE_SYNC_INTERVAL_MINUTES.minutes)

        // Finish the work a profile delete owed. A process that died between the
        // commit of the delete and the cleanup that waited for it left the
        // obligation behind, and the drafts of a deleted profile are still in the
        // store until somebody pays it. This is the desktop counterpart of the
        // Android entry point's call, against the same common class.
        GlobalContext.get().get<ProfileCleanupRecovery>().start()

        // SingularityTheme (inside App()) already wraps MaterialTheme.
        // Surface is the root visual container for the window content.
        // LocalDesktopImageLoader() sets Coil bitmap cache to 10% of heap
        // (default is 25%), saving ~80 MB on a 512 MB heap.
        //
        // The close request is the window's own (#1523): a Back with nothing left to pop
        // in the shell asks for this, so it takes exactly the path the close button takes
        // and anything the window manager runs on a close still runs. `remember`ed because
        // a fresh lambda per recomposition would invalidate every reader of the local.
        val closeWindow =
            remember(window) {
                { window.dispatchEvent(WindowEvent(window, WindowEvent.WINDOW_CLOSING)) }
            }
        CompositionLocalProvider(
            LocalWindowCloseRequest provides closeWindow,
            LocalDesktopShortcutDispatch provides shortcutDispatch,
        ) {
            Surface {
                LocalDesktopImageLoader()
                App(deepLinkTarget = launch.resolveDeepLinkTarget())
            }
        }
    }
}

internal class DesktopLaunchCli : CliktCommand(name = "singularity-todo") {
    val version: Boolean by option("--version").flag(default = false)
    private val mcpServer: Boolean by option(McpServerCommandProvider.TOOL_SERVER_FLAG).flag(default = false)
    private val agentFlag: Boolean by option("--agent").flag(default = false)
    private val screenInspectorFlag: Boolean by option("--screen-inspector").flag(default = false)

    // Accepted so profile args don't break desktop parsing; actual selection is handled downstream.
    private val profileId: String? by option("--profile-id")
    private val profileLabel: String? by option("--profile")
    private val deeplink: String? by option("--deeplink")
    private val deeplinkMagicEmail: String? by option("--deeplink-magic-email")
    private val deeplinkMagicToken: String? by option("--deeplink-magic-token")

    // jpackage and OS launchers may prepend the executable path as a positional arg.
    // The version flag is recognized wherever it appears; consume that single
    // launcher positional so it doesn't make --version (or other flags) fail parsing,
    // while keeping other unexpected positionals rejected.
    @Suppress("unused")
    private val launcherArg: String? by argument().optional().validate { value ->
        // Only accept values that look like an executable path passed by a launcher.
        // Reject arbitrary single tokens (e.g. "unexpected-command") to preserve
        // CLI validation for typos and unsupported invocations.
        require(
            value.contains('/') || value.contains('\\') ||
                value.endsWith(".exe") || value.endsWith(".bat") || value.endsWith(".cmd"),
        ) { "unexpected argument \"$value\"" }
    }

    init {
        context {
            allowInterspersedArgs = true
        }
    }

    override fun run() = Unit

    fun resolveDeepLinkTarget(): DeepLinkTarget? {
        val uri =
            deeplink?.takeIf { it.isNotBlank() }
                ?: legacyMagicLinkUri()
                ?: return null
        val request = runCatching { DeepLinkRequest(uri) }.getOrNull() ?: return null
        return runCatching { GlobalContext.get().get<DeepLinkRegistry>().resolve(request) }.getOrNull()
    }

    private fun legacyMagicLinkUri(): String? {
        val email = deeplinkMagicEmail?.takeIf { it.isNotBlank() } ?: return null
        val token = deeplinkMagicToken?.takeIf { it.isNotBlank() }.orEmpty()
        return AuthLinkSpec.uri(email, token)
    }
}

/**
 * Re-arm every future reminder at launch, then log what happened.
 *
 * A `systemd --user` transient unit dies with the user manager: reboot, logout, or
 * `daemon-reload` all leave the reminder rows in the database with no timer behind them.
 * Without this call a Desktop reminder works exactly once.
 *
 * The policy — which reminders, in what order, and what to do about one that fails to arm —
 * lives in [JvmReminderRearm] rather than here, because this file is an entry point that
 * no test executes. Everything with behaviour in it is therefore testable; what stays is
 * three `koin.get()` calls and a log line.
 */
private suspend fun rearmReminders(koin: Koin) {
    val log = Logger.withTag("rearm-reminders")
    val repository = koin.get<ReminderRepository>()
    val report =
        JvmReminderRearm.run(
            // The narrow arming contract, not the port: the re-arm asks the alarm store
            // what is armed before it arms anything, so a timer that is already armed for
            // this reminder and this moment is left alone instead of being destroyed and
            // created again — a recreation that fails would leave the reminder unarmed.
            scheduler = koin.get<ReminderArming>(),
            // Cross-profile, like the Android catch-up: a reminder for a profile that is not
            // active must still be armed, or it never fires until its owner switches to it.
            reminders = repository.observeAllProfiles().first(),
            // The graph's clock, not `Clock.System`: every other time decision in this codebase
            // reads it from DI so a test can drive it. A second time source in the same file is
            // how the two drift.
            nowEpochMs = koin.get<Clock>().now().toEpochMilliseconds(),
            // The list above is a snapshot, and a snapshot says nothing about the moment a
            // reminder fires now: the user or the calendar sync can move it while this pass
            // runs. The re-arm therefore reads the row again and arms it under the
            // coordinator, so it cannot replace the timer of a reminder that has been moved.
            coordinator = koin.get<ReminderMutationCoordinator>(),
            repository = repository,
            onFailure = { reminder, error ->
                log.e(error) { "Failed to re-arm reminder ${reminder.id.value}" }
            },
        )
    log.i { report.describe() }
}

/**
 * Runs one `fire-reminder` request to completion, then exits.
 *
 * ## Why `runBlocking` is correct here and nowhere else in this file
 *
 * A `main` that returns before its work finishes exits anyway: the JVM tears down once the
 * entry point returns, taking an in-flight coroutine with it. So the process whose entire
 * purpose is one notification *must* block until that notification is posted or lost. The
 * rule this suppresses exists to stop a long-lived application parking a thread it also
 * needs — this process has no other work, no UI, and no reason to stay alive afterwards,
 * so there is no thread to starve and nothing to deadlock against.
 *
 * The GUI path below is where a background scope belongs, and it does not use this.
 *
 * The profile bootstrap runs first and is not optional — `ReminderRepository.get` filters
 * by the active user, so a unit that fires before the profile resolves finds nothing and
 * reports `NotFound` for a reminder that exists.
 */
@Suppress("NoRunBlocking") // see KDoc: this process exists only to run the block below
private fun fireReminder(request: JvmReminderFireCommand.Request): ReminderDelivery.Outcome =
    runBlocking {
        prepareDataDirectory()
        initLogging(
            isDebug = System.getProperty("singularity.debug") == "true",
            version = appVersion().name,
            logDirectory = resolveApplicationRoot().absolutePath.toPath() / ".singularity-todo" / "logs",
        )
        // Deliberately the same module list the GUI uses, minus `gateModule`: a fire is a
        // database read and one notification, and reaching the release gate to do it would add
        // a network call to the path a user is waiting on for an alarm.
        startKoin {
            modules(listOf(platformModule(), coreLoggingModule()) + domainModule())
        }

        val koin = GlobalContext.get()
        val scope = createBackgroundScope(loggingBackgroundFailureHandler())
        // The ordering inside the runner — resolve the profile, then fire — is load-bearing
        // and lives where it can be tested, not in a file no test executes.
        withFireResources(scope) {
            JvmReminderFireRunner.run(koin, request)
        }
    }

/**
 * Runs the delivery and closes what this process opened — on every path.
 *
 * ## Why the closing cannot live after the happy path
 *
 * A `fire-reminder` process opens two things: the Koin graph, which owns the database
 * connection, and a background scope, which owns threads. Both have to be closed before
 * the process exits. The delivery, though, can fail in several ways that skip a
 * straight-line cleanup: the profile cannot be resolved, the database cannot be opened, the
 * notifier throws.
 *
 * Without a `finally`, a failing delivery leaves the graph open and the scope running. The
 * process still exits with a failure — the exception unwinds through `main`, and systemd
 * sees a failed unit, which is right — but the resources are then closed by the JVM's
 * shutdown rather than by the code that opened them, and the delivery's own error is the
 * only thing that survives the unwinding.
 *
 * ## Why the original error survives the cleanup
 *
 * A `finally` that throws replaces the exception that was already on its way out. The
 * delivery error is the fact the user and systemd need; a failure while closing is the
 * smaller one. So a cleanup failure is attached to the original as a suppressed exception
 * instead of taking its place — the same rule the reminder mover follows when its repair
 * fails under a cancelled coroutine.
 *
 * When the delivery itself succeeded, a cleanup failure has nothing to be attached to and
 * propagates on its own: there is no smaller fact to prefer over it.
 */
internal suspend fun <T> withFireResources(
    scope: CoroutineScope,
    block: suspend () -> T,
): T {
    val failure = AtomicReference<Throwable?>(null)
    try {
        return record(failure) { block() }
    } finally {
        closeFireResources(scope, failure.get())
    }
}

/**
 * Runs the delivery and remembers how it ended.
 *
 * The helper is not a suspend function on purpose. A cancellation that reaches it is
 * caught the way any other failure is caught - it is remembered, so a failure while
 * closing can be attached to it - and it is thrown on unchanged, so the coroutine still
 * ends cancelled rather than cancelled-and-reported-as-failed.
 */
private inline fun <T> record(
    failure: AtomicReference<Throwable?>,
    block: () -> T,
): T =
    try {
        block()
    } catch (error: RuntimeException) {
        failure.set(error)
        throw error
    }

/**
 * Closes what the fire process opened.
 *
 * A failure while closing is the smaller fact: it is attached to the delivery's failure
 * as a suppressed exception, so the delivery's own failure stays the one that reaches
 * systemd. Only when there is no failure to attach it to - the delivery succeeded - does
 * it become the failure of the process on its own.
 */
private fun closeFireResources(
    scope: CoroutineScope,
    failure: Throwable?,
) {
    try {
        scope.cancel()
        stopKoin()
    } catch (cleanupError: RuntimeException) {
        if (failure != null) {
            failure.addSuppressed(cleanupError)
        } else {
            throw cleanupError
        }
    }
}

/** Created before anything opens the database; both entry paths need the same three. */
private fun prepareDataDirectory() {
    val dataDir = File(resolveApplicationRoot(), ".singularity-todo")
    dataDir.mkdirs()
    File("$dataDir/attachments").mkdirs()
    File("$dataDir/backups").mkdirs()
}
