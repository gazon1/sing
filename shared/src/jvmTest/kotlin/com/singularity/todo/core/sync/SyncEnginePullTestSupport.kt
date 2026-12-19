package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.sync.work.FakeHlcFactory
import com.singularity.todo.core.sync.work.FakeSyncWorkScheduler
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.test.TestScope

/**
 * The engine the pull tests drive, shared by the pull suites.
 *
 * ## Why this is a file of its own
 *
 * The pull has two suites now: the one that says what a pull does to the cursor, and
 * the one that says what a pull does to the dead-letter shelf. They drive the same
 * engine, and a copy of the builder in each of them would be a second answer to "how
 * is the engine built for a pull test" — and the two copies would drift, so a test in
 * one suite would be exercising an engine the other suite never builds.
 *
 * So the builder is here, once, and both suites ask it for an engine. The clock is an
 * argument rather than a field of this file: the suites run concurrently, and a clock
 * shared between them would be one test's time moving another's.
 */
internal fun pullTestEngine(
    api: FakeSyncApiClient,
    scope: TestScope,
    clock: MutableClock,
    log: Logger,
    stateRepository: FakeSyncStateRepository = FakeSyncStateRepository(),
    auth: FakeSyncAuthRepository = FakeSyncAuthRepository(pullTestSession()),
    scopeProvider: FakeSyncScopeProvider = FakeSyncScopeProvider(pullTestScopeFor(auth)),
    deadLetterDao: SyncDeadLetterDao = FakeSyncDeadLetterDao(),
): SyncEngine {
    val engineScope = testScope(scope.backgroundScope)
    val state = SyncEngineState(log, NoOpCrashReportingPort())
    val outboxDao = FakeSyncOutboxDao()
    val outboxService =
        OutboxService(
            outboxDao = outboxDao,
            patchBuilder = productionPatchBuilder(),
            scopeProvider = scopeProvider,
            engineState = state,
            monoNow = { clock.now().toEpochMilliseconds() },
        )
    return SyncEngine(
        log = log,
        api = api,
        authRepository = auth,
        idGenerator = SequentialIdGenerator(),
        stateRepository = stateRepository,
        scopeProvider = scopeProvider,
        shadowDao = FakeSyncShadowDao(),
        patchBuilder = productionPatchBuilder(),
        outboxService = outboxService,
        _outboxDao = outboxDao,
        _deadLetterDao = deadLetterDao,
        writerProvider = { fakeSyncDocumentWriter() },
        scheduler = FakeSyncWorkScheduler(),
        // `backgroundScope`, not the test scope. The engine's init collects the auth
        // session forever, so a scope parented to the test's own job would leave an
        // active child at the end of the test body — which `runTest` reports as
        // UncompletedCoroutinesError after a full minute of waiting.
        clock = clock,
        scope = engineScope,
        crashReporter = NoOpCrashReportingPort(),
        syncAuthBridge = fakeSyncAuthBridge(auth),
        hlcFactory = FakeHlcFactory(),
    )
}

/** The session a signed-in fake auth repository reports. */
internal fun pullTestSession() = Session.SignedIn(UserId.generate(), "t@x.com", "access", "refresh")

/**
 * The profile the pull tests run under.
 *
 * One name for both suites, so a scope is never half-matched: the engine looks the
 * cursor up by `(owner, profile)`, and a suite that used a different name would seed
 * a cursor the engine never reads — and would pass by asserting against nothing.
 */
internal const val PULL_TEST_PROFILE_ID = "profile-1"

/**
 * A scope that matches the session the fake auth repository reports.
 *
 * Derived rather than hard-coded: the engine looks the cursor up by
 * `(owner, profile)`, so a test that seeded a cursor under a different owner
 * would silently assert against a row the engine never reads — and pass.
 */
internal fun pullTestScopeFor(
    auth: FakeSyncAuthRepository,
    profileId: String = PULL_TEST_PROFILE_ID,
): SyncScope {
    val session = auth.currentSession.value as Session.SignedIn
    return SyncScope(ownerId = session.userId.value, profileId = profileId)
}
