package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.sync.DeviceIdProvider
import io.github.gazon1.syncengine.contract.MonotonicClock
import io.github.gazon1.syncengine.contract.SyncCursorStore
import io.github.gazon1.syncengine.contract.SyncDiagnostics
import io.github.gazon1.syncengine.contract.SyncEventApplier
import io.github.gazon1.syncengine.contract.SyncStorage
import io.github.gazon1.syncengine.contract.SyncTransport
import io.github.gazon1.syncengine.contract.WallClock
import io.github.gazon1.syncengine.engine.PullPhase
import io.github.gazon1.syncengine.engine.PushPhase
import io.github.gazon1.syncengine.engine.SyncCoordinator
import io.github.gazon1.syncengine.engine.SyncEngine
import kotlin.time.Clock
import com.singularity.todo.core.sync.SyncScopeProvider as AppScopeProvider
import io.github.gazon1.syncengine.contract.SyncScopeProvider as EngineScopeProvider

/**
 * The one place the published engine is put together.
 *
 * ## Why the composition is the app's and not the library's
 *
 * The published engine is transport- and persistence-independent: it knows about
 * cycles, claims, settlements, cursors and outcomes, and it knows nothing about
 * Room, about Supabase, about the app's document types or about who is signed in.
 * Everything it needs from the app it asks for through the contract's ports.
 *
 * So the app's half of that is a set of adapters — and the adapters are useless apart:
 * a transport without a scope, a scope without a lease, a storage without a cursor
 * store. This class is where they meet, and it is the only place that meets them:
 * a second composition would be a second engine, and two engines writing the same
 * outbox is the one thing the cutover must never do.
 *
 * ## What the composition owns and what it borrows
 *
 * It owns the wiring and nothing else. The cycles, the retries, the coalescing and
 * the settlement are the library's; the tables, the RPCs, the document types and the
 * session are the app's. What this class does is name which of the app's things
 * answers which of the library's questions — once.
 *
 * ## The adapters are built once
 *
 * Every adapter here is built lazily and kept: the storage, the cursor store, the
 * transport and the applier are one instance each for the lifetime of the
 * composition. That is not a style preference — the cursor store and the transport
 * have to agree about the lease, and two instances of either would be two answers to
 * the question "which incarnation is this".
 *
 * The engine and the facade are built once for the same reason, and for one more:
 * the engine's cycle ids are unique within one engine, so a second engine would mint
 * the same ids and the diagnostics of two cycles would look like one.
 *
 * Every one of them is built lazily, and Kotlin's default lazy mode is synchronized:
 * callers that arrive at the same time and find the composition empty do not build it
 * twice. That is a promise about a race, so it is tested like one - the composition
 * test releases several callers into the first call at once and reads back what they
 * were given.
 *
 * ## The engine is behind the facade
 *
 * The composition hands out one thing: [SingSyncFacade]. The engine itself is a
 * private detail of this class, because the engine is a published artifact whose
 * vocabulary the app does not own — a caller that could reach it would learn that
 * vocabulary and would carry it into the app's own API. The facade is the app's
 * face of the engine, and it answers in the app's words.
 *
 * The constructor names one seam per collaborator, which is why it has more
 * parameters than the usual eight: a composition root is the one place where every
 * collaborator has to be named, and the names are what tell a reader which of the
 * app's things answers which of the library's questions.
 *
 * @param database the app's database — the same instance the app writes through.
 * @param leases the issuer that mints and verifies the lease of a scope.
 * @param scopes the scope the app's own sync path publishes.
 * @param documents the app's write path for a pulled document.
 * @param sessions the session of a lease, bound to the account that lease speaks for.
 * @param rpc the remote procedure, called with the captured token.
 * @param deviceIdProvider the identity this install pushes under.
 * @param clock the wall clock the engine stamps persisted timestamps with.
 * @param diagnostics the observer of the engine's typed events.
 * @param monotonicClock the clock the engine measures elapsed time with.
 */
@Suppress("LongParameterList")
class SyncEngineComposition(
    private val database: AppDatabase,
    private val leases: SyncScopeLeaseIssuer,
    private val scopes: AppScopeProvider,
    private val documents: PulledDocumentSink,
    private val sessions: SyncSessionSource,
    private val rpc: SyncSessionRpc,
    private val deviceIdProvider: DeviceIdProvider,
    private val clock: Clock,
    private val diagnostics: SyncDiagnostics = AppSyncDiagnostics(),
    private val monotonicClock: MonotonicClock = AppMonotonicClock(),
    private val coordinator: SyncCoordinator = SyncCoordinator(),
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val batchLimit: Int = DEFAULT_BATCH_LIMIT,
    private val pageLimit: Int = DEFAULT_PAGE_LIMIT,
    private val maxPages: Int = DEFAULT_MAX_PAGES,
) {
    /**
     * The storage of the outbox, the shadows and the shelf.
     *
     * The app's own tables, in the app's own transactions — the adapter is a
     * translation of the contract's vocabulary into the tables the app already keeps.
     */
    private val storage: SyncStorage by lazy { RoomSyncStorage(database, leases) }

    /**
     * The scope the engine may work on, in the engine's own words.
     */
    private val scopeProvider: EngineScopeProvider by lazy { AppSyncScopeProvider(scopes) }

    /**
     * The wall clock the engine stamps its persisted timestamps with.
     */
    private val wallClock: WallClock by lazy { AppWallClock(clock) }

    /**
     * The cursor of a scope, captured together with the lease that guards it.
     */
    private val cursorStore: SyncCursorStore by lazy { RoomSyncCursorStore(database, leases) }

    /**
     * The transport, bound to the session of the lease the cycle carries.
     */
    private val transport: SyncTransport by lazy {
        SupabaseSyncTransport(
            rpc = rpc,
            sessions = sessions,
            deviceIdProvider = deviceIdProvider,
        )
    }

    /**
     * The applier of the pulled events: the app's document types and the app's write
     * path, behind the contract's port.
     */
    private val applier: SyncEventApplier by lazy {
        AppSyncEventApplier(
            database = database,
            leases = leases,
            documents = documents,
        )
    }

    /**
     * The push phase: what the app sends, in the library's terms.
     */
    private val pushPhase: PushPhase by lazy {
        PushPhase(
            transport = transport,
            storage = storage,
            cursorStore = cursorStore,
            wallClock = wallClock,
            diagnostics = diagnostics,
            monotonicClock = monotonicClock,
            maxAttempts = maxAttempts,
            batchLimit = batchLimit,
        )
    }

    /**
     * The pull phase: what the app fetches, in the library's terms.
     */
    private val pullPhase: PullPhase by lazy {
        PullPhase(
            transport = transport,
            cursorStore = cursorStore,
            applier = applier,
            storage = storage,
            wallClock = wallClock,
            diagnostics = diagnostics,
            monotonicClock = monotonicClock,
            pageLimit = pageLimit,
            maxPages = maxPages,
        )
    }

    /**
     * The composed engine.
     *
     * One engine for the app, built once and kept: the composition builds it, and the
     * facade is the only thing that talks to it.
     *
     * It is built lazily rather than in the constructor for the same reason every other
     * adapter here is: the engine is the last thing to exist, and building it before
     * its collaborators would build it out of order. It is *kept* because a second
     * engine over one outbox is a second runtime - and because the engine's cycle ids
     * are unique within one engine, so two engines would mint the same ids and the
     * diagnostics of two cycles would look like one.
     */
    private val composedEngine: SyncEngine by lazy {
        SyncEngine(
            scopeProvider = scopeProvider,
            pushPhase = pushPhase,
            pullPhase = pullPhase,
            coordinator = coordinator,
            monotonicClock = monotonicClock,
            diagnostics = diagnostics,
        )
    }

    /**
     * The application's face of the composed engine.
     *
     * One facade over the one engine, so that two callers of the composition ask the
     * same engine for a cycle and the engine's own coalescing is what answers them.
     */
    private val composedFacade: SingSyncFacade by lazy {
        SingSyncFacade { composedEngine.requestSync() }
    }

    /**
     * The one facade of this composition.
     *
     * The only door out of this class: the engine behind it stays private, so the
     * published library's types never become part of the app's own API. Two calls
     * answer the same facade, and therefore the same engine and the same
     * coordinator — which is what makes the engine's own coalescing the answer to a
     * second request rather than a second runtime.
     */
    fun facade(): SingSyncFacade = composedFacade

    private companion object {
        /** How many times one patch is sent before it is shelved. */
        const val DEFAULT_MAX_ATTEMPTS: Int = 5

        /** How many patches one push request carries. */
        const val DEFAULT_BATCH_LIMIT: Int = 100

        /** How many events one pull request asks for. */
        const val DEFAULT_PAGE_LIMIT: Int = 100

        /** How many pages one pull reads before it holds the cursor. */
        const val DEFAULT_MAX_PAGES: Int = 100
    }
}
