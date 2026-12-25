package com.singularity.todo.core.di

import co.touchlab.kermit.Logger
import com.singularity.todo.bootstrap.AppSeedComposition
import com.singularity.todo.core.config.RemoteConfigPort
import com.singularity.todo.core.coroutines.createBackgroundScope
import com.singularity.todo.core.coroutines.loggingBackgroundFailureHandler
import com.singularity.todo.core.platform.monoClockMillis
import com.singularity.todo.core.sync.DataStoreHlcStore
import com.singularity.todo.core.sync.DataStoreSyncPrefs
import com.singularity.todo.core.sync.DeviceRegistrationService
import com.singularity.todo.core.sync.DeviceRegistryRepository
import com.singularity.todo.core.sync.HandlerRegistry
import com.singularity.todo.core.sync.HlcFactory
import com.singularity.todo.core.sync.HlcStore
import com.singularity.todo.core.sync.OutboxService
import com.singularity.todo.core.sync.PostgrestSyncRpc
import com.singularity.todo.core.sync.PullEventHandler
import com.singularity.todo.core.sync.PullPhase
import com.singularity.todo.core.sync.PushPhase
import com.singularity.todo.core.sync.RemoteConfigRepository
import com.singularity.todo.core.sync.RemoteConfigRepositoryImpl
import com.singularity.todo.core.sync.RoomSyncStateRepository
import com.singularity.todo.core.sync.SeedPlanner
import com.singularity.todo.core.sync.SupabaseSyncApiClient
import com.singularity.todo.core.sync.SyncAuthBridge
import com.singularity.todo.core.sync.SyncBootstrapper
import com.singularity.todo.core.sync.SyncCoordinator
import com.singularity.todo.core.sync.SyncDeviceApi
import com.singularity.todo.core.sync.SyncDeviceRepository
import com.singularity.todo.core.sync.SyncDocumentWriter
import com.singularity.todo.core.sync.SyncEngine
import com.singularity.todo.core.sync.SyncEngineState
import com.singularity.todo.core.sync.SyncPatchBuilder
import com.singularity.todo.core.sync.SyncPrefs
import com.singularity.todo.core.sync.SyncRepository
import com.singularity.todo.core.sync.SyncRepositoryImpl
import com.singularity.todo.core.sync.SyncRpc
import com.singularity.todo.core.sync.SyncRunner
import com.singularity.todo.core.sync.SyncScopeProvider
import com.singularity.todo.core.sync.SyncStateRepository
import com.singularity.todo.core.sync.SyncWorkBudget
import com.singularity.todo.core.version.appVersion
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.domain.port.ProfileRepository
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.sync.presentation.SyncViewModel
import com.singularity.todo.feature.tags.TagsRepository
import com.singularity.todo.feature.tags.domain.port.TagGroupRepository
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.feature.timetracking.domain.port.TimeTrackingRepository
import org.koin.core.module.dsl.viewModel
import org.koin.core.scope.Scope
import org.koin.dsl.module

/**
 * Sync-layer dependency graph.
 *
 * Extracted from [coreModule] so the sync write path (OutboxService, PushPhase,
 * PullPhase, SyncEngine) is independently verifiable and the DI graph stays
 * within Koin's compile-time-verifiable scope.
 *
 * ## Graph order
 *
 * `SyncAuthBridge` is registered before `SyncEngine` so the engine's `syncAuthBridge`
 * constructor parameter resolves immediately when the engine is first accessed.
 * All other bindings are lazy singletons — they are instantiated on first `get()`.
 * Because `OutboxService`, `PushPhase`, and `PullPhase` are also singletons, the
 * second and subsequent `get<SyncEngine>()` calls return the cached instance without
 * re-executing the binding block.
 *
 * ## SeedPlanner circular reference note
 *
 * `SeedPlanner` holds `{ get<SyncEngine>().enqueue(entity) }`.  The lambda is NOT
 * invoked during DI construction — it is called at bootstrap time by
 * `SyncBootstrapper` after `SyncEngine` has already been instantiated.  The
 * reference therefore does not cause a cycle at resolution time.
 */
fun syncModule(): org.koin.core.module.Module =
    module {
        // ─── Transport / RPC ───────────────────────────────────────────────────

        // HlcFactory is internal; SyncEngine depends on it.
        single {
            HlcFactory(
                deviceIdProvider = get(),
                clock = get(),
                scope = get(),
                hlcStore = get(),
            )
        }

        single<HlcStore> { DataStoreHlcStore(get()) }

        // The transport is built over the RPC port rather than over the vendor client,
        // so the parsing — where a 64-bit log position is read, and where a malformed
        // response has to become an AppError — is testable without a network.
        single<SyncRpc> { PostgrestSyncRpc(get()) }
        single { SupabaseSyncApiClient(get(), get()) }

        single<SyncDeviceApi> { get<SupabaseSyncApiClient>() }

        // Device registration and heartbeat: one implementation of the payload, used by
        // the sync cycle and matched against the server's registry contract.
        single { deviceRegistrationService() }
        single<DeviceRegistryRepository> { SyncDeviceRepository(get()) }

        // SyncPrefs: DataStore-backed (not in-memory).
        single<SyncPrefs> { DataStoreSyncPrefs(get(), get(), clock = get()) }

        // Patches are built here rather than inside SyncEngine, so the diff has one
        // owner and can be tested without a push path.
        single { SyncPatchBuilder(shadowDao = get(), hlcFactory = get(), idGenerator = get()) }

        // ─── SyncEngine bootstrap ──────────────────────────────────────────────

        // Bridges auth session changes to the sync scheduler.
        // Extracted from SyncEngine.init {} so the session-collecting logic owns its
        // own scope and can be tested independently.
        single {
            SyncAuthBridge(
                authRepository = get(),
                scheduler = get(),
                scope = get(),
            )
        }

        // SyncEngine is internal — feature modules must use SyncRepository.
        // Takes the per-scope state repository (for LSN tracking), the scope provider
        // (whose (owner, profile) the cycle applies to), the shadow store (the base a
        // diff is taken against) and SyncWorkScheduler (for auth-session init).
        //
        // PushPhase and PullPhase are constructed here so they receive the same
        // SyncEngineState holder that the engine exposes. All three share the same
        // MutableStateFlows and the same SyncPhaseReporter, keeping phase-ending
        // rules in one place.
        //
        // #177 fix: SyncBootstrapper is created AFTER the engine, and is given the engine
        // as a constructor parameter. Its init {} runs during this call and registers all
        // pull handlers. Previously it was a standalone single {} that nobody retrieved, so
        // Koin never instantiated it and zero handlers were registered in production.
        single { syncEngine() }

        // Force bootstrapper instantiation so its init {} runs and registers handlers.
        //
        // There is deliberately **no** `single { get<SyncEngine>() }` here. There used to
        // be, and it was a second definition of the same type: in Koin the last
        // definition wins, so this one replaced the real engine binding — and then the
        // bootstrapper's `get<SyncEngine>()` resolved *this* binding, which resolves
        // itself. The result was a `StackOverflowError` on the first MCP tool call,
        // after `singularity-todo MCP server started` had already been printed (#512).
        //
        // The comment that used to sit here claimed "the engine single {} has executed
        // above, so get<SyncEngine>() returns the cached engine". That was true only if
        // something had already forced the engine; nothing had, because every binding is
        // lazy until something asks for it.
        // PullEventHandler: extracted event-handling logic (protocol version guard,
        // JsonObject validation, CREATED/UPDATED/RESTORED/DELETED dispatch) so it lives
        // in one place and the Konsist rule "SyncBootstrapper must not own event-handling
        // logic" stays green. Created before SyncBootstrapper so it can be passed in.
        single {
            PullEventHandler(writer = get())
        }

        single {
            SyncBootstrapper(engine = get<SyncEngine>(), writer = get(), pullEventHandler = get())
        }

        // Backoff policy for rejected patches. One instance so the outbox, the push path
        // and the settings screen all agree on what "too many attempts" means.
        //
        // Explicit lambda, not `singleOf(::PatchRetryPolicy)`: Koin resolves the constructor
        // reflectively and does NOT apply Kotlin default arguments, so `singleOf` demands a
        // `Long` in the graph for `baseDelayMs` and `maxDelayMs` and fails at resolution time
        // with NoDefinitionFoundException. Constructing it here reads the budget from the
        // application configuration (`config/app-config/parts/Sync.pkl`).
        single { SyncWorkBudget.patchRetryPolicy }

        // Per-scope sync state, in the database rather than in flat preferences — the
        // download cursor is meaningless without knowing whose cursor it is. The legacy
        // DataStore values are adopted once, by the first scope to initialise.
        single<SyncStateRepository> {
            RoomSyncStateRepository(dao = get(), legacyPrefs = get(), idGenerator = get())
        }

        // Single owner of the sync cycle. Every trigger — periodic, user-initiated,
        // WorkManager — requests through it, so two cycles cannot overlap.
        //
        // The engine is resolved to a local rather than looked up inside the lambda:
        // a `get()` nested in a lambda argument is outside what the Koin compiler
        // plugin can verify, and an unverifiable graph is exactly the state this
        // project refuses to build with.
        single {
            val engine = get<SyncEngine>()
            SyncCoordinator(
                runCycle = { engine.syncOnce() },
                scope = get(),
                // The bootstrapper registers the pull handlers and nothing else asks
                // for it. Resolved here, at cycle time, so the graph's construction
                // does not re-enter the facade factory through the repositories.
                bootstrap = { get<SyncBootstrapper>() },
            )
        }

        // SyncRunner is internal.
        single { syncRunner() }

        // Public facade.
        single<SyncRepository> {
            SyncRepositoryImpl(
                engine = get(),
                runner = get(),
                coordinator = get(),
                api = get(),
                authRepository = get(),
            )
        }

        // RemoteConfigRepository (Supabase endpoint credentials — kept in core/sync, not renamed).
        single<RemoteConfigRepository> { RemoteConfigRepositoryImpl(get(), get()) }

        // RemoteConfigPort: Room + network-backed runtime config snapshot.
        // Consumes SyncApiClient (stub in MR-2) and Clock.
        single<RemoteConfigPort> {
            com.singularity.todo.core.config.RemoteConfigCacheRepositoryImpl(
                cacheDao = get(),
                syncApi = get(),
                log = get(),
                clock = get(),
                // The scope the bounded read runs in, created here rather than left to the
                // implementation's default, for the same reason the AuthRepository's scope
                // is created here: the dispatcher is the platform layer's job, and the
                // failure handler — mandatory, per `createBackgroundScope` — is attached by
                // the factory that owns it. One place to forget is one too many.
                readScope = createBackgroundScope(loggingBackgroundFailureHandler()),
            )
        }

        // SyncDocumentWriter: the one statement of "which repository stores which DocType".
        // Registered before the engine and the bootstrapper so both get the same table —
        // two lists would be two answers to that question. See #203.
        single { syncDocumentWriter() }

        // SeedPlanner: the one-time upload of data that existed before sign-in. The
        // planner itself is generic; which features contribute to the seed, and in
        // which order, is assembled by the application in the bootstrap package.
        single { seedPlanner() }

        // ─── Sync ViewModel ─────────────────────────────────────────────────

        // The sync scope is the one place that needs both the session and the
        // profile, which is why it is bound here and not in coreModule(): sync
        // state is keyed by (owner, profile), and neither half identifies a scope
        // on its own.
        single<SyncScopeProvider> { AuthProfileSyncScopeProvider(get(), get()) }

        // Named, not positional: every parameter below is a different type, and a positional
        // call silently reorders them the moment one moves.
        //
        // No `scope =` here on purpose. The ViewModel derives its own from crashReporter, so the
        // two failure paths cannot end up at different destinations. Passing both independently
        // is what NoDivergentScopeAndReporter reports.
        viewModel {
            SyncViewModel(
                repository = get(),
                stateRepository = get(),
                scopeProvider = get(),
                deviceRegistry = get(),
                crashReporter = get(),
            )
        }
    }

// ─── Binding bodies ─────────────────────────────────────────────────────────
//
// The `single { }` definitions stay inside `module { }` — that is where the Koin
// compiler plugin sees the types and can check the graph. Only the constructor
// calls moved out, into `Scope` receivers: a helper keeps `get()` inside the
// definition's own laziness (the instance is still built on first `get<>()`), and
// each one is now a name in the file rather than another forty lines of the
// module function.

/**
 * The engine, and the three collaborators that must share its
 * [SyncEngineState] — the outbox write path, the push phase and the pull phase.
 * Built in that order because each of the last three reads `state.phases`.
 *
 * ## Why this is `internal` and not `private`
 *
 * This is the one place the production graph assembles the sync engine, and it is
 * the place a required dependency can be left out: the pull phase is built here,
 * and a collaborator that is not handed to it is missing in production while every
 * test — which builds its own engine — stays green (#2241).
 *
 * So the function is reachable from the tests, and the test that exercises the
 * production composition path drives *this* function rather than a copy of it. A
 * private function would have left the only production assembly unreachable, which
 * is the state the regression test exists to end.
 */
internal fun Scope.syncEngine(): SyncEngine {
    val state =
        SyncEngineState(
            log = Logger.withTag("SyncEngine"),
            crashReporter = get(),
        )
    // One registry for the engine and for the pull that reads it: a handler the
    // engine accepts and the pull never sees is a handler that never runs.
    val handlerRegistry = HandlerRegistry()
    // Outbox write path: built after state so it can access state.phases.
    val outboxService =
        OutboxService(
            outboxDao = get(),
            patchBuilder = get(),
            scopeProvider = get(),
            engineState = state,
            monoNow = { monoClockMillis },
        )
    val pushPhase =
        PushPhase(
            api = get(),
            authRepository = get(),
            outboxDao = get(),
            deadLetterDao = get(),
            shadowDao = get(),
            idGenerator = get(),
            scopeProvider = get(),
            patchBuilder = get(),
            monoNow = { monoClockMillis },
            phases = state.phases,
            writerProvider = { get<SyncDocumentWriter>() },
            retryPolicy = get(),
            scope = get(),
            deviceIdProvider = get(),
        )
    // The pull reads the same registry the engine hands out, so a handler the
    // bootstrapper registers is a handler the pull applies. The lambda is not
    // invoked during construction.
    val pullPhase =
        PullPhase(
            api = get(),
            authRepository = get(),
            stateRepository = get(),
            clock = get(),
            scopeProvider = get(),
            phases = state.phases,
            getHandlers = { handlerRegistry.handlers },
            scope = get(),
            hlcFactory = get(),
            // The shelf the pull writes an unreadable event to. Without it the
            // pull would drop the event and move the cursor past it, and the
            // remote change this device could not read would be lost with no
            // row to find it by.
            deadLetterDao = get(),
            // The shadow of what the server holds, kept current on pull. Without
            // it the next push diffs against an empty base, and a lost-race
            // revert restores a stale document instead of the server's own.
            // The parameter is required, so this argument cannot be forgotten:
            // it was, and the pull silently skipped the refresh (#2241).
            shadowDao = get(),
        )
    return SyncEngine(
        log = Logger.withTag("SyncEngine"),
        api = get(),
        stateRepository = get(),
        scopeProvider = get(),
        outboxService = outboxService,
        _outboxDao = get(),
        _deadLetterDao = get(),
        scope = get(),
        crashReporter = get(),
        deviceRegistration = get(),
        handlerRegistry = handlerRegistry,
        state = state,
        pushPhase = pushPhase,
        pullPhase = pullPhase,
        syncAuthBridge = get(),
    )
}

private fun Scope.deviceRegistrationService(): DeviceRegistrationService =
    DeviceRegistrationService(
        deviceIdProvider = get(),
        metadata = get(),
        api = get(),
        appVersionName = appVersion().name,
        clock = get(),
    )

private fun Scope.syncRunner(): SyncRunner =
    SyncRunner(
        engine = get(),
        coordinator = get(),
        periodicTrigger = get(),
        authRepository = get(),
        stateRepository = get(),
        scopeProvider = get(),
        scope = get(),
    )

/** The one statement of "which repository stores which DocType". */
private fun Scope.syncDocumentWriter(): SyncDocumentWriter =
    SyncDocumentWriter(
        taskRepo = get<TaskRepository>(),
        noteRepo = get<NotesRepository>(),
        projectRepo = get<ProjectsRepository>(),
        tagRepo = get<TagsRepository>(),
        tagGroupRepo = get<TagGroupRepository>(),
        timeTrackingRepo = get<TimeTrackingRepository>(),
        profileRepo = get<ProfileRepository>(),
        currentUser = get<ProfileAwareCurrentUser>(),
    )

private fun Scope.seedPlanner(): SeedPlanner {
    // Which features contribute to the seed, and in which order, is the
    // application's decision; it is assembled in the bootstrap package, and the
    // planner here only knows the generic mechanism.
    val composition =
        AppSeedComposition.of(
            taskRepo = get<TaskRepository>(),
            noteRepo = get<NotesRepository>(),
            projectRepo = get<ProjectsRepository>(),
            tagRepo = get<TagsRepository>(),
            tagGroupRepo = get<TagGroupRepository>(),
        )
    return SeedPlanner(
        stateRepository = get(),
        enqueue = { entity -> get<SyncEngine>().enqueue(entity) },
        contributors = composition.contributors,
    )
}
