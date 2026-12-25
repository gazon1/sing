package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.ids.IdGenerator
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.sync.work.FakeHlcFactory
import com.singularity.todo.test.helpers.MutableClock
import kotlin.time.Clock

/**
 * The one place a test builds a [SyncEngine].
 *
 * ## Why the factory exists
 *
 * The engine used to build its own phases, out of raw dependencies it held only for
 * that purpose. Every test that wanted an engine therefore passed a dozen
 * collaborators to get a phase out of the other end, and every test built those
 * phases a little differently. That is how the production pull shipped without a
 * shadow store: the production graph assembled the phase one way and the tests
 * assembled it another, and the tests were the ones that were wired (#2241).
 *
 * The engine now takes its phases as required parameters, so the assembly is the
 * caller's job — and there has to be exactly one shape of that job. This is it: the
 * same shape as the production assembly (`Scope.syncEngine()`), with fakes
 * underneath. A test that needs a different collaborator names it; a test that
 * needs none gets the same defaults the production graph would give it.
 *
 * ## What a test must still say for itself
 *
 * The defaults here are the *shape*, not the behaviour: the transport, the auth
 * repository, the scope and the scope provider are named by every caller, because
 * those four decide what a cycle does. Everything else is machinery a test only
 * mentions when it is the thing under test.
 */
@Suppress("LongParameterList") // One named seam per collaborator, so a test says which one it replaces.
internal fun buildTestSyncEngine(
    api: SyncApiClient,
    authRepository: AuthRepository,
    scope: AutoCloseableCoroutineScope,
    scopeProvider: SyncScopeProvider,
    log: Logger = Logger.withTag("SyncEngine"),
    clock: Clock = MutableClock(),
    crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
    state: SyncEngineState = SyncEngineState(log, crashReporter),
    stateRepository: SyncStateRepository = FakeSyncStateRepository(),
    outboxDao: SyncOutboxDao = FakeSyncOutboxDao(),
    deadLetterDao: SyncDeadLetterDao = FakeSyncDeadLetterDao(),
    shadowDao: SyncShadowDao = FakeSyncShadowDao(),
    patchBuilder: SyncPatchBuilder = productionPatchBuilder(shadowDao),
    outboxService: OutboxService =
        OutboxService(
            outboxDao = outboxDao,
            patchBuilder = patchBuilder,
            scopeProvider = scopeProvider,
            engineState = state,
            monoNow = { clock.now().toEpochMilliseconds() },
        ),
    handlerRegistry: HandlerRegistry = HandlerRegistry(),
    deviceRegistration: DeviceRegistrationService? = null,
    writerProvider: () -> SyncDocumentWriter = { fakeSyncDocumentWriter() },
    retryPolicy: PatchRetryPolicy = SyncWorkBudget.patchRetryPolicy,
    hlcFactory: HlcFactory = FakeHlcFactory(),
    idGenerator: IdGenerator = SequentialIdGenerator(),
    syncAuthBridge: SyncAuthBridge = fakeSyncAuthBridge(authRepository),
    /**
     * The handlers the pull applies events with.
     *
     * The engine's own registry by default, so a handler registered through
     * [SyncEngine.registerHandler] is a handler the pull applies. A test that wants
     * the pull to see nothing says so.
     */
    pullHandlers: () -> Map<DocType, EntityApply> = { handlerRegistry.handlers },
): SyncEngine {
    val pushPhase =
        PushPhase(
            api = api,
            authRepository = authRepository,
            outboxDao = outboxDao,
            deadLetterDao = deadLetterDao,
            shadowDao = shadowDao,
            idGenerator = idGenerator,
            scopeProvider = scopeProvider,
            patchBuilder = patchBuilder,
            monoNow = { clock.now().toEpochMilliseconds() },
            phases = state.phases,
            writerProvider = writerProvider,
            retryPolicy = retryPolicy,
            scope = scope,
        )
    val pullPhase =
        PullPhase(
            api = api,
            authRepository = authRepository,
            stateRepository = stateRepository,
            clock = clock,
            scopeProvider = scopeProvider,
            phases = state.phases,
            getHandlers = pullHandlers,
            scope = scope,
            hlcFactory = hlcFactory,
            deadLetterDao = deadLetterDao,
            shadowDao = shadowDao,
        )
    return SyncEngine(
        log = log,
        api = api,
        stateRepository = stateRepository,
        scopeProvider = scopeProvider,
        outboxService = outboxService,
        _outboxDao = outboxDao,
        _deadLetterDao = deadLetterDao,
        syncAuthBridge = syncAuthBridge,
        scope = scope,
        crashReporter = crashReporter,
        deviceRegistration = deviceRegistration,
        handlerRegistry = handlerRegistry,
        state = state,
        pushPhase = pushPhase,
        pullPhase = pullPhase,
    )
}
