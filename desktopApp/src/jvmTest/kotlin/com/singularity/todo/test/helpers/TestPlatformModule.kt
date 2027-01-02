package com.singularity.todo.test.helpers

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.auth.oauth.OAuthBrowser
import com.singularity.todo.core.auth.oauth.OAuthRedirectSocket
import com.singularity.todo.core.backup.BackupCodec
import com.singularity.todo.core.config.BuildProfilePort
import com.singularity.todo.core.config.JvmBuildProfile
import com.singularity.todo.core.config.RemoteConfigPort
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.di.AttachmentDirQualifier
import com.singularity.todo.core.di.BackupDirQualifier
import com.singularity.todo.core.di.LogDirQualifier
import com.singularity.todo.core.di.PreviewImageDirQualifier
import com.singularity.todo.core.files.FileOpener
import com.singularity.todo.core.files.FileRevealer
import com.singularity.todo.core.files.FileSharePort
import com.singularity.todo.core.files.FileSourceFactory
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.core.files.SharePort
import com.singularity.todo.core.linkpreview.HostAddressResolver
import com.singularity.todo.core.linkpreview.JvmHostAddressResolver
import com.singularity.todo.core.log.LogBundleExporter
import com.singularity.todo.core.notifications.JvmNotificationSettingsPort
import com.singularity.todo.core.notifications.NotificationSettingsPort
import com.singularity.todo.core.notifications.Notifier
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.JvmCrashReportingPort
import com.singularity.todo.core.observability.ToolCallEvent
import com.singularity.todo.core.observability.ToolCallLog
import com.singularity.todo.core.observability.ToolCallRecorder
import com.singularity.todo.core.platform.DeviceMetadata
import com.singularity.todo.core.platform.HostEnvironmentPort
import com.singularity.todo.core.platform.JvmDeviceMetadata
import com.singularity.todo.core.platform.JvmHostEnvironment
import com.singularity.todo.core.platform.haptics.Haptic
import com.singularity.todo.core.platform.haptics.createHaptic
import com.singularity.todo.core.security.ArchiveCrypto
import com.singularity.todo.core.security.JvmArchiveCrypto
import com.singularity.todo.core.security.SecureStoragePort
import com.singularity.todo.core.settings.SettingsDataStoreMigration
import com.singularity.todo.core.settings.SettingsMigrationGate
import com.singularity.todo.core.sync.SyncPeriodicTrigger
import com.singularity.todo.core.sync.work.SyncWorkScheduler
import com.singularity.todo.core.work.BackgroundJobCatalog
import com.singularity.todo.core.work.BackgroundWorkScheduler
import com.singularity.todo.core.work.KmpWorkManagerBackgroundWorkScheduler
import com.singularity.todo.feature.calendarSync.auth.GoogleAccessTokenProvider
import com.singularity.todo.feature.calendarSync.auth.GoogleGrantRedeemer
import com.singularity.todo.feature.calendarSync.auth.GoogleGrantRevoker
import com.singularity.todo.feature.calendarSync.data.NoopCalendarProvider
import com.singularity.todo.feature.calendarSync.data.NoopCalendarSyncRepositoryImpl
import com.singularity.todo.feature.calendarSync.domain.port.CalendarAppQueries
import com.singularity.todo.feature.calendarSync.domain.port.CalendarProviderPort
import com.singularity.todo.feature.calendarSync.domain.port.CalendarSyncRepository
import com.singularity.todo.feature.calendarSync.work.CalendarSyncWorkScheduler
import com.singularity.todo.feature.calendarSync.work.GoogleSyncPeriodicTrigger
import com.singularity.todo.feature.calendarSync.work.NoopCalendarSyncWorkScheduler
import com.singularity.todo.feature.pomodoro.PomodoroConfig
import com.singularity.todo.feature.pomodoro.PomodoroTaskListProvider
import com.singularity.todo.feature.pomodoro.PomodoroTimer
import com.singularity.todo.feature.reminders.CrossProcessReminderLock
import com.singularity.todo.feature.reminders.ProcessLocalReminderLock
import com.singularity.todo.feature.reminders.ReminderArming
import com.singularity.todo.feature.reminders.ReminderScheduler
import com.singularity.todo.test.fakes.FakeAppDatabase
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeCalendarAppQueries
import com.singularity.todo.test.fakes.FakeFileOpener
import com.singularity.todo.test.fakes.FakeFileRevealer
import com.singularity.todo.test.fakes.FakeUnitOfWork
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock

/**
 * The JVM platform bindings a desktop flow test needs, rebuilt without touching
 * the developer's machine.
 *
 * This deliberately does **not** call `platformModule()`. That module hands out real
 * files under the user's home — the SQLite path, the DataStore files and the backups
 * directory all resolve against `System.getProperty("user.home")` in production — and
 * OS-backed ports that shell out to `secret-tool`, `notify-send` and `at`. `user.home`
 * is process-global, so two tests that redirect it race: one test's temp directory is
 * deleted while the other is still opening it, which surfaces as `SQLiteException` code
 * 14 (`SQLITE_CANTOPEN`) in whatever test happened to lose.
 *
 * Instead the data layer is [FakeAppDatabase] — an in-memory implementation of the
 * same [AppDatabase] contract, same DAO interfaces, reactive through
 * `MutableStateFlow`, no Room runtime and no files — and every OS-touching port
 * gets an inert implementation. `PreferenceDataStoreFactory` is the one thing that
 * genuinely needs a file, so each test gets a uniquely named one under a
 * single JVM-wide temp directory removed at exit, never mid-run.
 *
 * ## Why a list of modules
 *
 * The mirror is split in three — the data layer, the settings storage, and the
 * OS-touching ports — because one module function carrying all of it sat exactly on
 * detekt's `LongMethod` limit, so the next definition pushed it over. A list of
 * modules at the root scope is also the shape the production graph uses
 * (`domainModule()` returns a list, and `includes()` is avoided on purpose: it
 * creates a child scope whose bindings siblings cannot see).
 */
fun testPlatformModule(): List<Module> = listOf(testDataLayerModule(), testSettingsModule(), testOsPortModule())

/**
 * The in-memory data layer: the database, the unit of work and every DAO.
 */
private fun testDataLayerModule(): Module =
    module {
        // ─── Data layer ────────────────────────────────────────────────────────
        single<AppDatabase> { FakeAppDatabase() }
        // The repositories open one of these around every write-then-enqueue pair. This has
        // to be the pass-through, and it has to be *this* class specifically: `FakeAppDatabase`
        // extends the generated `AppDatabase`, so it is a `RoomDatabase` by type but was never
        // opened by Room, and Room's `coroutineScope` is a `lateinit` that only Room's own
        // initialisation assigns. Binding `RoomUnitOfWork` here therefore threw
        // `UninitializedPropertyAccessException: lateinit property coroutineScope` on the first
        // write of any test that saved a task — caught as a generic "Save failed" on screen,
        // with the editor left open and nothing in the database.
        //
        // Whether a block actually rolls back is asserted in `UnitOfWorkIsAtomicTest`, against
        // a real database, because that is the only place the property can be observed. See
        // `FakeUnitOfWork` for the same note in Kotlin.
        single<UnitOfWork> { FakeUnitOfWork() }

        // The tool-call records, in memory. The real platform module writes them to the
        // application's own data directory; a test has no business writing files, and a
        // missing binding would leave the in-app agent silently unobserved.
        single<ToolCallLog> { InMemoryToolCallLog() }
        single { ToolCallRecorder(log = get(), nowEpochMillis = { System.currentTimeMillis() }) }
        single { get<AppDatabase>().taskDao() }
        single { get<AppDatabase>().noteDao() }
        single { get<AppDatabase>().projectDao() }
        single { get<AppDatabase>().tagDao() }
        // The full-text index. The repositories read it when the search asks for a
        // word, so a graph without it cannot answer a search at all — and the
        // failure surfaces as a `NoDefinitionFoundException` inside composition,
        // which Compose retries every frame.
        single { get<AppDatabase>().ftsDao() }
        single { get<AppDatabase>().tagGroupDao() }
        single { get<AppDatabase>().projectInheritedTagGroupDao() }
        single { get<AppDatabase>().syncOutboxDao() }
        // Added with phases 2.4 and 2.5 and missed here, so the desktop flow tests
        // could not build a graph. `TestPlatformModuleParityTest` is what says so —
        // and it only says so once the graph is actually built by the tests that
        // resolve these, which is why a mirror can drift for a long time unnoticed.
        single { get<AppDatabase>().syncStateDao() }
        single { get<AppDatabase>().syncShadowDao() }
        single { get<AppDatabase>().syncDeadLetterDao() }
        single { get<AppDatabase>().remoteConfigDao() }
        single { get<AppDatabase>().remoteConfigCacheDao() }
        single { get<AppDatabase>().attachmentDao() }
        single { get<AppDatabase>().attachmentCleanupDao() }
        // The journal of the work a profile wipe owes outside the database: the
        // production platform module binds it, so the test module has to bind it
        // too — `TestPlatformModuleParityTest` is the one that says so.
        single { get<AppDatabase>().profileCleanupObligationDao() }
        single { get<AppDatabase>().reminderDao() }
        single { get<AppDatabase>().projectReminderDao() }
        single { get<AppDatabase>().checklistDao() }
        single { get<AppDatabase>().llmUsageDao() }
        single { get<AppDatabase>().profileDao() }
        single { get<AppDatabase>().agendaViewDao() }
        single { get<AppDatabase>().savedSearchDao() }
        single { get<AppDatabase>().calendarSyncTaskMapDao() }
        // Google-sync DAOs. FakeAppDatabase already implements all three; without the bindings
        // the production parity test reports them as missing, and the real graph would throw
        // NoDefinitionFoundException the moment a Google pass resolved its engine.
        single { get<AppDatabase>().calendarSyncStateDao() }
        single { get<AppDatabase>().googleEventShadowDao() }
        single { get<AppDatabase>().calendarImportEventDao() }
        single { get<AppDatabase>().timeEntryDao() }
        single { get<AppDatabase>().proposalDao() }
        single { get<AppDatabase>().proposalItemDao() }
        // Attachment annotations. `26316f2b` added the DAO and bound it in the production
        // `platformModule`, but not here — so `TestPlatformModuleParityTest` reported the
        // mirror as incomplete, and a graph resolving the annotation repository would throw
        // `NoDefinitionFoundException` from inside a Composable, which Compose retries every
        // frame: an endless redraw that reads as a hang rather than as a missing binding.
        // `FakeAppDatabase` already implements the DAO.
        single { get<AppDatabase>().annotationDao() }
        // The built-in chat transcript. `platformModule` binds both DAOs beside the
        // other per-feature ones; without them here the mirror is incomplete and a
        // graph resolving `ChatViewModel` throws `NoDefinitionFoundException` — the
        // production parity test reports it, and a real chat screen would too.
        // `FakeAppDatabase` implements both.
        single { get<AppDatabase>().chatConversationDao() }
        single { get<AppDatabase>().chatMessageDao() }
    }

/**
 * The settings storage — the DataStore files the settings repositories read — and
 * the one-shot migration gate that production binds beside them.
 */
private fun testSettingsModule(): Module =
    module {
        // ─── Settings storage ───────────────────────────────────────────────────
        // The three named bindings mirror platformModule(); domainModule()'s
        // appearance and settings repositories resolve the primary one.
        //
        // The one-shot migration gate comes with them: platformModule() binds it, and
        // the parity check compares the two graphs' registrations, so a type the
        // production graph binds and this one lacks is reported as missing. The gate
        // is never started here — the test stores are empty, so there is nothing to
        // migrate — but it is bound, so the mirror is complete.
        single {
            SettingsMigrationGate(
                migration =
                    SettingsDataStoreMigration(
                        legacyDataStore = get(named("settings")),
                        userSettingsDataStore = get(named("user_settings")),
                        stateDataStore = get(named("state")),
                    ),
                scope = get<CoroutineScope>(),
            )
        }
        single(qualifier = named("user_settings")) { testDataStore("user_settings") }
        single(qualifier = named("state")) { testDataStore("state") }
        single(qualifier = named("settings")) { testDataStore("settings_legacy") }
        single<DataStore<Preferences>> { testDataStore("user_settings_primary") }
        // The active profile's own file, as in platformModule().
        single(qualifier = named("profile_state")) { testDataStore("profile_state") }
        // Google sync runs on desktop, and the coordinator resolves its settings from here.
        // Without it, a graph that resolves the coordinator throws instead of skipping a pass.
        single(qualifier = named("calendar_sync")) { testDataStore("calendar_sync") }

        // ─── Settings screen (SettingsViewModel) ────────────────────────────────
        //
        // Found 2026-10-07, and it is the reason no desktop flow test had ever opened
        // Settings: `SettingsViewModel` takes `LogBundleExporter` and `FileSharePort`, and
        // `platformModule()` — which binds both — is *replaced* by this module in the test
        // harness, so the whole Settings screen died at construction with
        //   InstanceCreationException: Could not create instance for '…SettingsViewModel'
        // and the dialog's failure path swallowed it into a generic "Save failed"-style
        // message. The screen rendered nothing and nothing said why.
        //
        // The cause is the harness's shape, not a missing production binding: replacing the
        // platform module means every definition in it must be re-declared, and two were not.
        // That is the cost of the substitution, and it is paid silently — which is why the
        // gap went unnoticed until a test actually navigated there.
        //
        // `LogBundleExporter` gets the *real* implementation against the in-memory filesystem
        // rather than `FakeLogBundleExporter`: its constructor only reads a directory path, and
        // exercising the real ZIP writer here is what would catch a change to it. The fake
        // remains available for tests that want an inert one.
        single { LogBundleExporter(get(LogDirQualifier), get(), get()) }

        // Inert rather than `JvmFileSharePort`, for the same reason as `InertSharePort` above:
        // the real one hands a file to the host desktop's file manager. The log-export row on
        // Settings → Account is the only caller, and a test that presses it wants the failure
        // mode, not a window opening on a CI box with no display.
        single<FileSharePort> { InertFileSharePort() }
    }

/**
 * Every port the production platform module binds that would touch the OS, the
 * network, or a daemon — inert, real-but-harmless, or reused as production classes.
 */
private fun testOsPortModule(): Module =
    module {
        // ─── Ports that would otherwise touch the OS ────────────────────────────
        // coreModule() binds the real SupabaseAuthRepository, whose session never
        // resolves without a network call, so ProfileAwareCurrentUser yields no
        // user id and every user-scoped write fails its ownership check.
        // FakeAuthRepository reports Session.Anonymous, which AuthGuard treats as
        // signed in and which gives the write path a user to scope to.
        single<AuthRepository> { FakeAuthRepository() }
        single<RemoteConfigPort> { FakeRemoteConfigPort() }
        single<SecureStoragePort> { InMemorySecureStorage() }
        single<FileSystem> { InMemoryFileSystem() }
        single<FileRevealer> { FakeFileRevealer() }
        single<FileOpener> { FakeFileOpener() }
        single<FileSourceFactory> { InertFileSourceFactory() }
        single<SharePort> { InertSharePort() }
        single<BackupCodec> { UnusedBackupCodec() }
        // The archive's cryptography. The real one, not a fake: the archive's format is
        // shared between the platforms, and a test that opened a differently-sealed
        // archive would be testing a format nobody ships.
        single<ArchiveCrypto> { JvmArchiveCrypto() }
        // The directories, qualified the way the production platform modules qualify
        // them. An unqualified `String` in the graph is a trap: Koin resolves a `String`
        // parameter *by type*, so a directory that belongs to something else gets used
        // for it without a word. That is how the attachments ended up in the log
        // directory.
        single<String>(BackupDirQualifier) { tempRoot().resolve("backups").absolutePath }
        single<String>(LogDirQualifier) { tempRoot().resolve("logs").absolutePath }
        single<String>(AttachmentDirQualifier) { tempRoot().resolve("attachments").absolutePath }

        // Mirrors PlatformModule.jvm.kt: the preview images live under the app root, and
        // the resolver is the real JVM one — it reads the platform resolver and touches
        // nothing else, so a fake would only be a way to be wrong.
        single<String>(PreviewImageDirQualifier) { tempRoot().resolve("preview_images").absolutePath }
        single<HostAddressResolver> { JvmHostAddressResolver() }

        // ─── The Google sign-in ──────────────────────────────────────────────────────
        //
        // Four more definitions that `platformModule()` binds and this module did not.
        // They are inert rather than real: the browser would take the machine's focus and
        // the redirect would wait for a human, so a test that presses "Connect Google"
        // gets an error rather than a hang.
        single<OAuthBrowser> { InertOAuthBrowser() }

        single<OAuthRedirectSocket> { InertOAuthRedirectSocket() }

        single<GoogleGrantRedeemer> { InertGoogleGrantRedeemer() }

        // The revoke half of a disconnect: a test that presses the button wants the
        // wiring, not a credential cancelled at Google.
        single<GoogleGrantRevoker> { InertGoogleGrantRevoker() }

        single<GoogleAccessTokenProvider> { InertGoogleAccessTokenProvider() }

        // ─── Background work ──────────────────────────────────────────────────────
        //
        // The next five were found by widening `TestPlatformModuleParityTest` from DAO
        // names to every port type, on 2026-10-07 — the same day the two above were found
        // by hand. Each was a definition `platformModule()` binds and this module did not,
        // so any flow test that reached the code resolving it would have thrown *inside
        // composition*, which Compose retries every frame: an endless redraw loop
        // presenting as a hang, with no exception the test could catch.
        //
        // `HostEnvironmentPort` is the real `JvmHostEnvironment`: it reads two system
        // properties and touches nothing else, so a fake would only be a way to be wrong.
        single<HostEnvironmentPort> { JvmHostEnvironment() }

        single<DeviceMetadata> { JvmDeviceMetadata() }

        // Which Supabase project this build talks to (#3850). The real one: the desktop
        // application is a developer's tool, so it talks to the development project, and
        // the answer is a constant — a fake could only be a way to be wrong.
        single<BuildProfilePort> { JvmBuildProfile() }

        // Inert for the rest, because their production forms are exactly what a test must
        // not start: the production background work scheduler claims the ownership of the
        // application's database and owns a scheduler engine for the rest of the run, and
        // the `DelayLoop*PeriodicTrigger` runs a delay loop that outlives its own class and
        // makes every later timing measurement depend on test ordering.
        // The production graph binds the durable scheduler under its concrete type as
        // well: the shutdown of the application closes it through that binding, so that
        // the ownership lease on the database is given back. The mirror has to carry the
        // same type, or `TestPlatformModuleParityTest` reports the graph as incomplete —
        // and a missing definition throws INSIDE composition, which Compose retries every
        // frame.
        //
        // What the *port* hands out is the inert one, and it is a single instance: a flow
        // test must not start the durable backend, which would claim the ownership of a
        // database the test owns and would outlive the test that started it. The concrete
        // binding below mirrors the production shape — it is created, never asked to do
        // anything, and the backend inside it is opened lazily on the first command.
        single { InertBackgroundWorkScheduler() }
        single<BackgroundWorkScheduler> { get<InertBackgroundWorkScheduler>() }
        single<KmpWorkManagerBackgroundWorkScheduler> {
            KmpWorkManagerBackgroundWorkScheduler(
                catalog = get<BackgroundJobCatalog>(),
                database = get<AppDatabase>(),
                clock = get<Clock>(),
                scope = get<CoroutineScope>(),
                crashReporter = get<CrashReportingPort>(),
            )
        }
        single<Notifier> { RecordingNotifier() }
        single<GoogleSyncPeriodicTrigger> { InertGoogleSyncPeriodicTrigger() }

        // The bare `CoroutineScope` the two `DelayLoop*` implementations above resolve
        // through `get()`. Present only so the *shape* of the production graph is complete:
        // nothing in the test graph resolves it, because nothing binds a trigger that would
        // use it. A type never named in a `get<X>()` is invisible to both the Koin compiler
        // and the DAO scan — this binding exists so the next one of those is not a
        // `NoDefinitionFoundException` on a screen no test has reached yet.
        single<CoroutineScope> { alreadyCancelledScope() }
        // The dispatcher the heavy work runs on: sealing an archive, exporting one,
        // reading one. Mirrors PlatformModule.jvm.kt — `commonMain` may not name a
        // dispatcher, so the graph has to carry one.
        single<CoroutineDispatcher> { Dispatchers.IO }
        // Mirrors PlatformModule.jvm.kt. Note the *reason* has changed: when TaskTitleRow and
        // ChecklistItemRow resolved this through koinInject they needed it bound here, because
        // koinInject throws in a preview. They now read LocalHaptic, whose default is NoOpHaptic,
        // so nothing in the UI injects this any more — but the App root does, and a missing
        // definition still hangs the flow in failure capture.
        single<Haptic> { createHaptic() }

        // Same reason, same failure mode. AppTracer is Android-only, so the JVM port is inert;
        // the definition still has to exist because the gate ViewModel resolves it in a binding
        // that a flow test instantiates.
        single<CrashReportingPort> { JvmCrashReportingPort() }

        // The notification settings screen is a platform fact, and the desktop has none:
        // the JVM port reports `isSupported = false`, which is what the Task Detail reminder
        // sheet needs to decide not to offer a settings action. The real JVM class is reused
        // rather than re-faked — a fake could claim to open something that does not exist.
        single<NotificationSettingsPort> { JvmNotificationSettingsPort() }

        // ─── Schedulers ─────────────────────────────────────────────────────────
        // NoopCalendarSyncRepository / NoopCalendarProvider are JVM-ready production
        // classes, so they are reused rather than re-faked.
        // One instance, two views: the port the rest of the app asks, and the narrow one
        // the launch-time re-arm asks. The production module binds them the same way, so
        // a test graph sees the same scheduler the app does.
        single<ReminderArming> { InertReminderScheduler() }
        single<ReminderScheduler> { get<ReminderArming>() }
        // The reminder lock of the Desktop is a lock file; a test that only builds the
        // graph does not need one, and a file lock would put a real file on the
        // developer's machine. The inert implementation has the same contract and
        // serializes nothing across processes — which is what a test that never starts a
        // second process needs.
        single<CrossProcessReminderLock> { ProcessLocalReminderLock }
        // Inert, not the real `JvmSyncWorkScheduler`: on Desktop the real one hands work to
        // a `BackgroundWorkScheduler`, which starts a daemon loop that would outlive the test.
        // See [InertSyncWorkScheduler] for why this seam has two spellings rather than one.
        //
        // This line pointed at `NoopSyncWorkScheduler` until 276a70e3 deleted that class in
        // favour of the working scheduler, and the file is only compiled by `:desktopApp:test`
        // — step 10 of the gate — so the breakage reached `main` intact.
        single<SyncWorkScheduler> { InertSyncWorkScheduler() }
        // Never fires. The desktop production binding starts a daemon coroutine loop,
        // and a test that started one would keep a thread alive for the rest of the run
        // and make the suite's timing depend on how many tests ran before it.
        single<SyncPeriodicTrigger> { InertSyncPeriodicTrigger() }
        single<CalendarSyncRepository> { NoopCalendarSyncRepositoryImpl() }
        single<CalendarProviderPort> { NoopCalendarProvider() }
        single<CalendarSyncWorkScheduler> { NoopCalendarSyncWorkScheduler() }
        single<CalendarAppQueries> { FakeCalendarAppQueries(emptyList()) }

        // ─── Pomodoro ───────────────────────────────────────────────────────────
        single<PomodoroConfig> { PomodoroConfig() }
        single<PomodoroTaskListProvider> { EmptyPomodoroTaskListProvider() }
        factory<PomodoroTimer> { TestPomodoroTimer(taskListProvider = get(), config = get()) }
    }

/**
 * One temp directory per JVM, removed on exit.
 *
 * It has to outlive individual tests: `PreferenceDataStoreFactory` takes a
 * `FileLock` on its file, and deleting a locked file mid-suite produces failures
 * that look like flaky assertions rather than the infrastructure bug they are.
 */
private fun tempRoot(): File = TempDirHolder.root

private object TempDirHolder {
    val root: File by lazy {
        val dir = Files.createTempDirectory("singularity-desktop-ui-test").toFile()
        Runtime.getRuntime().addShutdownHook(Thread { dir.deleteRecursively() })
        dir
    }
}

private val dataStoreCounter = AtomicInteger()

private fun testDataStore(name: String): DataStore<Preferences> {
    val file = tempRoot().resolve("$name-${dataStoreCounter.incrementAndGet()}.preferences_pb")
    return PreferenceDataStoreFactory.create { file }
}

/**
 * A periodic trigger that never fires.
 *
 * The desktop production binding starts a daemon coroutine loop; a test that
 * started one would keep a thread alive for the rest of the run and make the
 * suite's timing depend on how many tests ran before it.
 */
class InertSyncPeriodicTrigger : SyncPeriodicTrigger {
    override fun start(interval: kotlin.time.Duration) = Unit

    override fun stop() = Unit
}

/** A [ToolCallLog] that keeps the records in memory. */
class InMemoryToolCallLog : ToolCallLog {
    val events = mutableListOf<ToolCallEvent>()

    override fun record(event: ToolCallEvent) {
        events += event
    }
}
