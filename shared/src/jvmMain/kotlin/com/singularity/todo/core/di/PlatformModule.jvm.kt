package com.singularity.todo.core.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.singularity.todo.core.auth.oauth.JvmOAuthBrowser
import com.singularity.todo.core.auth.oauth.JvmOAuthRedirectSocket
import com.singularity.todo.core.auth.oauth.OAuthBrowser
import com.singularity.todo.core.auth.oauth.OAuthRedirectSocket
import com.singularity.todo.core.backup.BackupCodec
import com.singularity.todo.core.backup.JvmBackupCodec
import com.singularity.todo.core.config.BuildProfilePort
import com.singularity.todo.core.config.JvmBuildProfile
import com.singularity.todo.core.coroutines.createBackgroundScope
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.AppDatabaseFactory
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.database.contract.createSqlDriver
import com.singularity.todo.core.database.contract.wipeIfNotRoomManaged
import com.singularity.todo.core.files.FileOpener
import com.singularity.todo.core.files.FileRevealer
import com.singularity.todo.core.files.FileSharePort
import com.singularity.todo.core.files.FileSourceFactory
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.core.files.JvmFileOpener
import com.singularity.todo.core.files.JvmFileRevealer
import com.singularity.todo.core.files.JvmFileSharePort
import com.singularity.todo.core.files.JvmFileSourceFactory
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.files.JvmSharePort
import com.singularity.todo.core.files.SharePort
import com.singularity.todo.core.linkpreview.HostAddressResolver
import com.singularity.todo.core.linkpreview.JvmHostAddressResolver
import com.singularity.todo.core.log.LogBundleExporter
import com.singularity.todo.core.notifications.JvmNotificationSettingsPort
import com.singularity.todo.core.notifications.JvmNotifier
import com.singularity.todo.core.notifications.NotificationSettingsPort
import com.singularity.todo.core.notifications.Notifier
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.JvmCrashReportingPort
import com.singularity.todo.core.observability.JvmFileToolCallLog
import com.singularity.todo.core.observability.ToolCallLog
import com.singularity.todo.core.observability.ToolCallRecorder
import com.singularity.todo.core.observability.crashReportingFailureHandler
import com.singularity.todo.core.platform.DeviceMetadata
import com.singularity.todo.core.platform.HostEnvironmentPort
import com.singularity.todo.core.platform.JvmDeviceMetadata
import com.singularity.todo.core.platform.JvmHostEnvironment
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.platform.haptics.Haptic
import com.singularity.todo.core.platform.haptics.createHaptic
import com.singularity.todo.core.security.ArchiveCrypto
import com.singularity.todo.core.security.JvmArchiveCrypto
import com.singularity.todo.core.security.JvmSecureStorage
import com.singularity.todo.core.security.SecureStoragePort
import com.singularity.todo.core.settings.SettingsDataStoreMigration
import com.singularity.todo.core.settings.SettingsMigrationGate
import com.singularity.todo.core.sync.DelayLoopSyncPeriodicTrigger
import com.singularity.todo.core.sync.SyncCoordinator
import com.singularity.todo.core.sync.SyncPeriodicTrigger
import com.singularity.todo.core.sync.work.JvmSyncWorkScheduler
import com.singularity.todo.core.sync.work.SyncWorkScheduler
import com.singularity.todo.core.work.BackgroundWorkScheduler
import com.singularity.todo.core.work.KmpWorkManagerBackgroundWorkScheduler
import com.singularity.todo.feature.calendarSync.auth.GoogleAccessTokenProvider
import com.singularity.todo.feature.calendarSync.auth.GoogleGrantRedeemer
import com.singularity.todo.feature.calendarSync.auth.GoogleGrantRevoker
import com.singularity.todo.feature.calendarSync.auth.GoogleTokenClient
import com.singularity.todo.feature.calendarSync.auth.LocalGoogleAccessTokenProvider
import com.singularity.todo.feature.calendarSync.auth.LocalGoogleGrantRedeemer
import com.singularity.todo.feature.calendarSync.auth.LocalGoogleGrantRevoker
import com.singularity.todo.feature.calendarSync.data.JvmCalendarAppQueries
import com.singularity.todo.feature.calendarSync.data.NoopCalendarProvider
import com.singularity.todo.feature.calendarSync.data.NoopCalendarSyncRepositoryImpl
import com.singularity.todo.feature.calendarSync.domain.port.CalendarProviderPort
import com.singularity.todo.feature.calendarSync.domain.port.CalendarSyncRepository
import com.singularity.todo.feature.calendarSync.sync.GoogleSyncCoordinator
import com.singularity.todo.feature.calendarSync.work.CalendarSyncWorkScheduler
import com.singularity.todo.feature.calendarSync.work.DelayLoopGoogleSyncPeriodicTrigger
import com.singularity.todo.feature.calendarSync.work.GoogleSyncPeriodicTrigger
import com.singularity.todo.feature.calendarSync.work.NoopCalendarSyncWorkScheduler
import com.singularity.todo.feature.pomodoro.JvmPomodoroTaskListProvider
import com.singularity.todo.feature.pomodoro.JvmPomodoroTimer
import com.singularity.todo.feature.pomodoro.PomodoroTaskListProvider
import com.singularity.todo.feature.pomodoro.PomodoroTimer
import com.singularity.todo.feature.reminders.CrossProcessReminderLock
import com.singularity.todo.feature.reminders.JvmCrossProcessReminderLock
import com.singularity.todo.feature.reminders.JvmReminderScheduler
import com.singularity.todo.feature.reminders.ReminderArming
import com.singularity.todo.feature.reminders.ReminderScheduler
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.koin.core.module.Module
import org.koin.core.qualifier.named
import org.koin.dsl.module
import java.io.File

/**
 * JVM/desktop platform bindings — Room 3 (same stack as Android, no extra native deps).
 *
 * Database layout mirrors `PlatformModule.android.kt`: one [AppDatabase] singleton, all
 * DAOs wired through Koin.
 */
actual fun platformModule(): Module = jvmPlatformModule(applicationRoot = resolveApplicationRoot())

/**
 * The JVM platform bindings, with every file rooted at [applicationRoot].
 *
 * Production passes the user's home. A test passes a temporary directory, so the same
 * bindings — database, DataStore files, backups/logs/attachments, host environment —
 * can be resolved without reading, writing or deleting anything under the developer's
 * real home. `user.home` is process-global and cannot be redirected per test: two tests
 * that set it race for it. Passing the root is what makes isolation possible.
 */
@Suppress("LongMethod") // one binding list; splitting it would only move the lines
fun jvmPlatformModule(applicationRoot: File): Module =
    module {
        // `~/.singularity-todo`, under whichever root this module was given.
        val applicationDir = File(applicationRoot, ".singularity-todo")

        // ─── Dispatchers ──────────────────────────────────────────────────────

        // The dispatcher the heavy work runs on: sealing an archive, exporting one,
        // reading one. Choosing it here is the platform's business — `commonMain`
        // is not allowed to name a dispatcher, and a test can hand in its own.
        single<CoroutineDispatcher> { Dispatchers.IO }

        // ─── Room Database ────────────────────────────────────────────────────

        single<AppDatabase> {
            val dbPath = File(applicationDir, "singularity-todo.db").path
            applicationDir.mkdirs()
            // On the JVM the path may contain a pre-Room hand-rolled SQLite file
            // (user_version=0, wrong column set). Wipe it before Room opens the connection
            // so fallbackToDestructiveMigration can recreate the schema cleanly.
            wipeIfNotRoomManaged(dbPath)
            AppDatabaseFactory.build(createSqlDriver(), dbPath)
        }

        // One write transaction for the repositories that write a synced row and the
        // patch describing it. See ADR
        // 2026-10-05-who-owns-a-row-and-the-patch-that-describes-it.
        single<UnitOfWork> { RoomUnitOfWork(get()) }

        single { get<AppDatabase>().taskDao() }
        single { get<AppDatabase>().noteDao() }
        single { get<AppDatabase>().projectDao() }
        single { get<AppDatabase>().tagDao() }
        single { get<AppDatabase>().ftsDao() }
        single { get<AppDatabase>().tagGroupDao() }
        single { get<AppDatabase>().projectInheritedTagGroupDao() }
        single { get<AppDatabase>().syncOutboxDao() }
        single { get<AppDatabase>().syncDeadLetterDao() }
        single { get<AppDatabase>().syncStateDao() }
        single { get<AppDatabase>().syncShadowDao() }
        single { get<AppDatabase>().remoteConfigDao() }
        single { get<AppDatabase>().remoteConfigCacheDao() }
        single { get<AppDatabase>().attachmentDao() }
        single { get<AppDatabase>().attachmentCleanupDao() }
        // The journal of the work a profile wipe owes outside the database. Bound
        // here for the same reason as the cleanup journal above: the wipe resolves
        // it by type.
        single { get<AppDatabase>().profileCleanupObligationDao() }
        single { get<AppDatabase>().annotationDao() }
        single { get<AppDatabase>().reminderDao() }
        single { get<AppDatabase>().projectReminderDao() }
        single { get<AppDatabase>().checklistDao() }
        single { get<AppDatabase>().llmUsageDao() }
        single { get<AppDatabase>().profileDao() }
        single { get<AppDatabase>().agendaViewDao() }
        single { get<AppDatabase>().savedSearchDao() }
        // The three Google-sync DAOs. Bound on desktop for the same reason they are bound on
        // Android: the engine resolves them by type, so a desktop graph without them throws
        // NoDefinitionFoundException on the first pass instead of skipping one.
        single { get<AppDatabase>().calendarSyncStateDao() }
        single { get<AppDatabase>().googleEventShadowDao() }
        single { get<AppDatabase>().calendarImportEventDao() }
        // Bound on desktop for the same reason as the three above: the profile wipe
        // resolves it by type, and a desktop graph without it throws
        // NoDefinitionFoundException the moment the wipe runs.
        single { get<AppDatabase>().calendarSyncTaskMapDao() }
        single { get<AppDatabase>().timeEntryDao() }
        single { get<AppDatabase>().proposalDao() }
        single { get<AppDatabase>().proposalItemDao() }
        single { get<AppDatabase>().chatConversationDao() }
        single { get<AppDatabase>().chatMessageDao() }

        // ─── DataStore (split: user settings + state) ─────────────────────────
        // File-level caching: the SAME DataStore instance is returned for the same
        // file path regardless of how many times PreferenceDataStoreFactory.create {}
        // is called. This prevents "multiple DataStores active for the same file"
        // errors in tests where platformModule() may be called more than once.
        val userSettingsDs: DataStore<Preferences> =
            cachedJvmDataStore(File(applicationDir, "user_settings.preferences_pb"))
        val stateDs: DataStore<Preferences> =
            cachedJvmDataStore(File(applicationDir, "state.preferences_pb"))
        val settingsLegacyDs: DataStore<Preferences> =
            cachedJvmDataStore(File(applicationDir, "settings.preferences_pb"))

        // One-shot migration: v0 flat-key settings → v1 split + namespaced.
        // Idempotent: skips if state.preferences_pb already has settings_schema_version.
        //
        // Bound, not started. Running it here meant a background migration against the
        // user's real settings files every time the module was *built* — including in a
        // test that only compares registrations. The settings bindings below start it on
        // first use; see SettingsMigrationGate.
        single {
            SettingsMigrationGate(
                migration = SettingsDataStoreMigration(settingsLegacyDs, userSettingsDs, stateDs),
                scope = CoroutineScope(get<CoroutineDispatcher>()),
            )
        }

        // Named DataStore bindings — used by SettingsRepository and migration.
        single(qualifier = named("user_settings")) {
            get<SettingsMigrationGate>().ensureStarted()
            userSettingsDs
        }
        single(qualifier = named("state")) { stateDs }
        single(qualifier = named("settings")) { settingsLegacyDs }

        // The active profile, in a file of its own.
        //
        // Its own file so that the settings file can be opened by a second process — the
        // tool server an external agent is handed — without that file saying anything
        // about the profile the user is working in. See ActiveProfileState.
        single(qualifier = named("profile_state")) {
            cachedJvmDataStore(File(applicationDir, "profile_state.preferences_pb"))
        }

        // Primary DataStore<Preferences> binding — what SettingsRepository consumes.
        // Resolving it is the first use of the settings, so it is also what starts the
        // one-shot migration.
        single<DataStore<Preferences>> {
            get<SettingsMigrationGate>().ensureStarted()
            userSettingsDs
        }

        // Separate file for the calendar-sync settings, mirroring the Android binding.
        // Google's chosen calendar lives here, and without it the desktop trigger's first
        // cycle cannot resolve GoogleSyncCoordinator — a missing DataStore that surfaces as
        // "background sync silently does nothing" rather than as a startup crash.
        single(qualifier = named("calendar_sync")) {
            cachedJvmDataStore(File(applicationDir, "calendar_sync.preferences_pb"))
        }

        // ─── Platform Ports ────────────────────────────────────────────────

        // The secure store's directory is the root this module was given, not a
        // property read inside the store: `user.home` is process-global, so a store
        // that resolved it itself could only ever point at one directory per JVM.
        single<SecureStoragePort> { JvmSecureStorage(storageDirectory = applicationRoot.toPath()) }

        // Which Supabase project this build talks to (#3850). The desktop
        // application is a developer's tool: it talks to the development
        // project, and a developer points it at another one with the system
        // properties the desktop override reads.
        single<BuildProfilePort> { JvmBuildProfile() }

        // The cryptography of the encrypted backup archive. The JDK's providers, so the
        // desktop adds no dependency for it — see `ArchiveCrypto`.
        single<ArchiveCrypto> { JvmArchiveCrypto() }

        // NoOp on JVM — TaskTitleRow / ChecklistItemRow inject Haptic unconditionally,
        // so the definition must exist or task detail composition fails.
        single<Haptic> { createHaptic() }

        single<FileSystem> { JvmFileSystem() }

        single<HostEnvironmentPort> { JvmHostEnvironment(userHome = applicationRoot.absolutePath) }

        single<DeviceMetadata> { JvmDeviceMetadata() }

        // The tool-call records. The same writer serves the desktop app and the MCP server,
        // which is why it lives in the platform module rather than in one of them: two
        // writers would be two formats, and a report that reads one of them would miss
        // half of what happened.
        single<ToolCallLog> {
            JvmFileToolCallLog(
                directory = get<HostEnvironmentPort>().applicationDataDirectory() + "/tool-calls",
            ).also { it.purgeExpired() }
        }

        single { ToolCallRecorder(log = get(), nowEpochMillis = { System.currentTimeMillis() }) }

        // The revealer opens the same directory the attachment storage writes to, so it
        // takes the bound directory rather than computing a second copy of the path.
        single<FileRevealer> { JvmFileRevealer(attachmentsDirectory = get(AttachmentDirQualifier)) }
        single<FileOpener> { JvmFileOpener() }

        single<FileSourceFactory> { JvmFileSourceFactory() }

        single<SharePort> { JvmSharePort() }

        single<FileSharePort> { JvmFileSharePort() }

        single<BackupCodec> { JvmBackupCodec() }

        // ─── The OAuth consent step ─────────────────────────────────────────
        //
        // The browser and the loopback socket are the two pieces of the sign-in
        // that touch the operating system. Everything that decides something about
        // the redirect lives in common code.
        single<OAuthBrowser> { JvmOAuthBrowser() }

        single<OAuthRedirectSocket> { JvmOAuthRedirectSocket() }

        // NoOp on JVM — the definition must exist even though it is inert, or
        // injection throws inside composition and Compose retries every frame.
        single<CrashReportingPort> { JvmCrashReportingPort() }

        single<String>(BackupDirQualifier) { File(applicationDir, "backups").path }

        single<String>(LogDirQualifier) { File(applicationDir, "logs").path }

        // The same folder the desktop's file revealer opens.
        single<String>(AttachmentDirQualifier) { File(applicationDir, "attachments").path }

        // Preview images: derived, disposable, and safe to clear with the app's cache.
        single<String>(PreviewImageDirQualifier) { File(applicationDir, "preview_images").path }

        // The resolver the preview fetcher judges an address with. Bound per platform
        // because "what does this name resolve to" is the platform's answer, and a name
        // is the only thing an SSRF check can be fooled by.
        single<HostAddressResolver> { JvmHostAddressResolver() }

        single { LogBundleExporter(get(LogDirQualifier), get(), get()) }

        // ─── Pomodoro Timer ─────────────────────────────────────────────────

        single<PomodoroTaskListProvider> { JvmPomodoroTaskListProvider() }

        // Present on Android and missing here, which is why the desktop graph could
        // not be built: `DelayLoopSyncPeriodicTrigger` below resolves a CoroutineScope
        // through a bare `get()`, so neither the Koin compiler's diagnostic nor the
        // DAO scan in PlatformModuleMirrorTest could see the dependency — a type that
        // is never named in a `get<X>()` is invisible to both. The binding itself is
        // a background scope owned by the graph, identical to the Android one.
        single<CoroutineScope> { createBackgroundScope(crashReportingFailureHandler(get())) }
        single {
            com.singularity.todo.feature.pomodoro
                .PomodoroConfig()
        }
        factory<PomodoroTimer> {
            JvmPomodoroTimer(
                get(),
                get(),
                get(),
                com.singularity.todo.core.coroutines
                    .createBackgroundScope(crashReportingFailureHandler(get())),
                get(),
                get(),
            )
        }

        // ─── Notifications ────────────────────────────────────────────────
        // `JvmNotifier` probes the host rather than reporting a constant: the
        // `notify-send` binary is measured once (an installed binary stays installed) and
        // the session bus is read at every check (the bus belongs to the running session
        // and comes and goes with it). The scheduler's own capability is the conjunction of
        // this and systemd's, so a headless box correctly reports no reminders.
        single<Notifier> { JvmNotifier() }

        // The desktop has no system notification settings to open — the permission is
        // never refused there — so the port reports that it has nothing to open.
        single<NotificationSettingsPort> { JvmNotificationSettingsPort() }

        // ─── Reminders across processes ───────────────────────────────────
        //
        // The Desktop delivers a one-shot reminder in a `fire-reminder` process that
        // systemd runs — a second JVM with its own Koin graph and its own mutex. The
        // reminder rows are in the shared database, so the two processes write the same
        // state; the lock that keeps them from interleaving has to be something both can
        // see, and a file is.
        //
        // The path is the app's own directory, so the app and the unit lock the same
        // file: it does not depend on the profile or on the reminder, and the operating
        // system releases it if the holder dies.
        single<CrossProcessReminderLock> {
            JvmCrossProcessReminderLock(File(applicationDir, "reminder.lock"))
        }

        // ─── Reminder Scheduler ────────────────────────────────────────────
        // Arms one `systemd --user` transient timer per reminder. `ReminderRepository` is
        // needed by `cancelByTask` to enumerate the task's reminders; there is no
        // system-wide job list to enumerate, which is the containment property that
        // outlived the deleted `at` backend.
        //
        // Bound as the narrow arming contract first: the launch-time re-arm asks the
        // alarm store what is armed before it arms anything, and only the Desktop backend
        // can answer that. One instance, two views of it — the re-arm asks for the narrow
        // one, everything else for the port.
        single<ReminderArming> { JvmReminderScheduler(get(), get(), get()) }
        single<ReminderScheduler> { get<ReminderArming>() }

        // ─── Sync Scheduler ─────────────────────────────────────────────────

        // Periodic sync on the JVM: a delay loop. The desktop has no background job
        // scheduler, and this is the trigger that actually runs — the previous type test
        // (`scheduler is NoOpSyncScheduler`) never selected it on the JVM binding.
        single<SyncPeriodicTrigger> {
            DelayLoopSyncPeriodicTrigger(
                request = { get<SyncCoordinator>().request() },
                scope = get(),
            )
        }

        // WorkManager scheduler — JVM no-op stub (sync is not supported on desktop).
        // Real, not a no-op: `SyncEngine` calls enqueuePush() on every sign-in, and this used
        // to discard it silently. Registry row `SyncWorkScheduler` records why.
        single<SyncWorkScheduler> { JvmSyncWorkScheduler(get()) }

        // The desktop background work scheduler: the published Room-backed KMP
        // WorkManager backend, running in the application's own database.
        //
        // The database is the application's — the backend keeps the scheduler state in
        // tables it creates inside it and never closes it. The scope is the graph's
        // background scope, and the clock is the graph's clock, so the schedule the tests
        // see is the schedule the application runs.
        //
        // Only the port type is bound. The desktop's own shutdown closes the scheduler,
        // and it finds it through the port as well — a second binding under the concrete
        // type would be a second name for the same object, and the parity guard between
        // the production graph and the test graph would then demand a definition the
        // test graph has no reason to have.
        single<BackgroundWorkScheduler> {
            KmpWorkManagerBackgroundWorkScheduler(
                catalog = get(),
                database = get<AppDatabase>(),
                clock = get(),
                scope = get(),
                // The wall-clock schedules are read in the zone the graph reads them in, not
                // in a zone the adapter guesses for itself.
                zone = get<TimeZoneProvider>().current(),
                crashReporter = get(),
            )
        }

        // ─── Calendar Sync ────────────────────────────────────────────────

        // Calendar sync is Android-only; JVM provides no-op stubs.
        single<CalendarSyncRepository> {
            NoopCalendarSyncRepositoryImpl()
        }

        single<CalendarProviderPort> {
            NoopCalendarProvider()
        }

        single<CalendarSyncWorkScheduler> {
            NoopCalendarSyncWorkScheduler()
        }

        single<com.singularity.todo.feature.calendarSync.domain.port.CalendarAppQueries> {
            JvmCalendarAppQueries()
        }

        // Google sync on the desktop: the same delay loop the app's own sync uses, because
        // Google sync is network plus Room and needs no platform API. The system calendar sync
        // above is a no-op here for the opposite reason — it is a ContentResolver projection.
        //
        // The coordinator is resolved per cycle rather than captured, so a profile switch is
        // picked up by the next pass instead of being frozen at startup.
        single<GoogleSyncPeriodicTrigger> {
            DelayLoopGoogleSyncPeriodicTrigger(
                coordinatorProvider = { get<GoogleSyncCoordinator>() },
                scope = get(),
            )
        }

        // ─── The Google grant ────────────────────────────────────────────────
        //
        // The grant is redeemed on the *device*, and the token is renewed there too.
        //
        // A Desktop OAuth client is a public client: Google lets it exchange a code and
        // renew a refresh token without a client secret. The desktop is the user's own
        // machine, so the refresh token belongs in the user's own keystore — and no server
        // is involved at all.
        single<GoogleGrantRedeemer> {
            LocalGoogleGrantRedeemer(
                tokenClientFactory = { clientId -> GoogleTokenClient(httpClient = get(), clientId = clientId) },
            )
        }

        single<GoogleAccessTokenProvider> {
            LocalGoogleAccessTokenProvider(
                credentialStore = get(),
                clientIdResolver = get(),
                secureStorage = get(),
                tokenClientFactory = { clientId -> GoogleTokenClient(httpClient = get(), clientId = clientId) },
            )
        }

        // The revoke stays on the device: the refresh token is in the desktop's own
        // keystore and Google's revoke endpoint needs no client secret, so there is
        // nothing for a server to do here.
        //
        // The client is built without a client id on purpose: the revoke endpoint takes
        // the token alone, and a person who removed the client id before pressing
        // "Disconnect" must still be able to revoke what the app gave them.
        single<GoogleGrantRevoker> {
            LocalGoogleGrantRevoker(
                credentialStore = get(),
                tokenClientFactory = { GoogleTokenClient(httpClient = get()) },
            )
        }
    }

/**
 * Process-wide cache: ensures the same [DataStore] instance is returned for the
 * same file path. [PreferenceDataStoreFactory.create] uses FileLock so only one
 * DataStore can be open per file — caching prevents the "multiple DataStores active"
 * error when [platformModule] is called multiple times (e.g. in tests).
 */
private val dataStoreCache = mutableMapOf<String, DataStore<Preferences>>()

private fun cachedJvmDataStore(file: File): DataStore<Preferences> =
    dataStoreCache.getOrPut(file.absolutePath) {
        PreferenceDataStoreFactory.create { file }
    }
