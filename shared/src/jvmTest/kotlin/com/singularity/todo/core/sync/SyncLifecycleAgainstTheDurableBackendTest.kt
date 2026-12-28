@file:Suppress("NoRunBlocking")

package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.di.AuthProfileSyncScopeProvider
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.sync.work.JvmSyncWorkScheduler
import com.singularity.todo.core.work.BackgroundJob
import com.singularity.todo.core.work.BackgroundJobCatalog
import com.singularity.todo.core.work.KmpWorkManagerBackgroundWorkScheduler
import com.singularity.todo.core.work.SyncPushJob
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileRepository
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.kind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * The lifecycle of the desktop sync scheduling, against the real durable backend.
 *
 * The push and the periodic schedule are one job on the desktop — both are
 * `SyncPushJob.ID` — so the two callers that drive them (`SyncAuthBridge` and
 * `SyncRunner`) share one cancellation. That is a coupling the code states, but a
 * statement is not a fact: what matters is what the *backend* holds after the session
 * and the settings have moved.
 *
 * So this file wires the real pieces together — the real bridge, the real runner, the
 * real JVM trigger and scheduler, and the published Room-backed backend over a
 * file-backed database — and reads the answer off the registrations the backend holds.
 * Nothing here asserts that a method was called; every assertion is about the state the
 * durable backend is in.
 *
 * ## Why the file uses `runBlocking` and a real dispatcher
 *
 * The backend is a real engine on a real clock: it polls its own table and runs the work
 * on threads it owns. Virtual time cannot drive it, so the tests block on the real work
 * and read the real state — the same shape as `KmpWorkManagerBackgroundWorkSchedulerTest`.
 */
@Tag("slow")
@Tag("slow:data")
@Suppress("LargeClass") // the lifecycle of one job: the session, the scope and the settings
class SyncLifecycleAgainstTheDurableBackendTest {
    private val clock = FakeClock(Instant.parse("2026-03-01T00:00:00Z"))
    private val fixtures = mutableListOf<DatabaseTestFixture>()
    private val scopes = mutableListOf<CoroutineScope>()
    private val schedulers = mutableListOf<KmpWorkManagerBackgroundWorkScheduler>()
    private val worlds = mutableListOf<World>()
    private val reported = mutableListOf<Pair<Throwable, String>>()

    private val crashReporter =
        object : CrashReportingPort {
            override fun report(
                error: Throwable,
                issueKey: String,
            ) {
                reported += error to issueKey
            }

            override fun addBreadcrumb(message: String) = Unit
        }

    @AfterEach
    fun tearDown() =
        runBlocking {
            worlds.forEach { world ->
                world.runner.close()
                world.bridge.close()
            }
            worlds.clear()
            schedulers.forEach { scheduler ->
                runCatching { scheduler.close() }.onFailure { failure ->
                    Logger.withTag("sync-lifecycle-test").e(failure) { "the scheduler did not close cleanly" }
                }
            }
            schedulers.clear()
            scopes.forEach { it.cancel() }
            scopes.clear()
            fixtures.forEach { it.close() }
            fixtures.clear()
            reported.clear()
        }

    @Test
    fun signingInRunsThePushAndArmsThePeriodicChain() =
        runBlocking {
            val world = world(autoSyncEnabled = true)

            world.auth.set(signedIn())

            // The push: the bridge turns the session into an immediate run, and the
            // immediate run is a registration the engine claims right away.
            awaitCycles(world, atLeast = 1)

            // The periodic chain: the runner arms it, and it stays armed because the
            // clock of this test does not move.
            val chain = awaitArmedChain(world)
            assertEquals(
                1,
                chain.size,
                "the session armed more than one periodic chain: ${world.chainRows()}",
            )
        }

    @Test
    fun signingOutLeavesNoPeriodicChainArmed() =
        runBlocking {
            val world = world(autoSyncEnabled = true)
            world.auth.set(signedIn())
            awaitArmedChain(world)

            world.auth.set(Session.SignedOut)

            awaitCancelledChain(world)
            assertTrue(
                world.armedChains().isEmpty(),
                "a signed-out device kept a periodic chain: ${world.chainRows()}",
            )
        }

    @Test
    fun anAccountlessSessionLeavesNoPeriodicChainArmed() =
        runBlocking {
            listOf(Session.Anonymous(UserId.generate()), Session.Loading).forEach { session ->
                val world = world(autoSyncEnabled = true)
                world.auth.set(signedIn())
                awaitArmedChain(world)

                world.auth.set(session)

                awaitCancelledChain(world)
                assertTrue(
                    world.armedChains().isEmpty(),
                    "$session kept a periodic chain armed: ${world.chainRows()}",
                )
            }
        }

    @Test
    fun turningAutoSyncOffLeavesNoPeriodicChainArmed() =
        runBlocking {
            val world = world(autoSyncEnabled = true)
            world.auth.set(signedIn())
            awaitArmedChain(world)

            world.state.setAutoSyncEnabled(world.scope, false)

            awaitCancelledChain(world)
            assertTrue(
                world.armedChains().isEmpty(),
                "auto-sync was turned off and the periodic chain stayed armed: ${world.chainRows()}",
            )
        }

    @Test
    fun theSessionComingBackArmsThePeriodicChainAgain() =
        runBlocking {
            val world = world(autoSyncEnabled = true)
            world.auth.set(signedIn())
            val first = awaitArmedChain(world).single()

            world.auth.set(Session.SignedOut)
            awaitCancelledChain(world)

            world.auth.set(signedIn())
            val second = awaitArmedChain(world).single()

            assertTrue(
                second.id != first.id,
                "the chain that came back is the one that was cancelled: ${world.chainRows()}",
            )
            assertEquals(
                1,
                world.armedChains().size,
                "the session that came back left two chains armed: ${world.chainRows()}",
            )
        }

    @Test
    fun repeatedStateChangesLeaveOneChainArmed() =
        runBlocking {
            val world = world(autoSyncEnabled = true)

            repeat(3) {
                world.auth.set(signedIn())
                awaitArmedChain(world)
                world.auth.set(Session.SignedOut)
                awaitCancelledChain(world)
            }
            world.auth.set(signedIn())
            awaitArmedChain(world)

            val rows = world.chainRows()
            assertEquals(
                1,
                world.armedChains().size,
                "the repeated changes left competing chains: $rows",
            )
            assertEquals(
                rows.map { it.id }.distinct().size,
                rows.size,
                "the repeated changes armed the same registration twice: $rows",
            )
        }

    /**
     * The known gap: with auto-sync off, the sign-in push is dropped.
     *
     * The push and the periodic schedule are one job on the desktop, and the runner's
     * `stopScheduledSync` cancels the whole job when the settings say "no background
     * sync". The sign-in push is that job, so it goes with it — and the sync cycle the
     * sign-in asks for never runs. Android does not do this: its push and its periodic
     * work are two different unique work names, so cancelling the periodic leaves the
     * push alone.
     *
     * The test pins the behaviour as it is, so that the gap is visible in the code and
     * not only in a comment. It fails when the coupling is broken — which is the point:
     * the remedy is a separate worker identity, and that is a decision of its own.
     */
    @Test
    fun signingInWithAutoSyncOffCancelsThePushBecauseBothAreOneJob() =
        runBlocking {
            val world = world(autoSyncEnabled = false, blocking = true)

            world.auth.set(signedIn())

            // The push only ends because the cancellation of the periodic reached it: the
            // work it carries never finishes on its own, so a registration that stayed
            // armed would wait here until the timeout.
            awaitSettledImmediate(world)
            assertEquals(
                0,
                world.repository.completedCycles,
                "the sign-in completed a cycle although the periodic cancellation took its push: ${world.rows()}",
            )
        }

    // ─── The world the tests run in ──────────────────────────────────────────

    /**
     * The real pieces, wired the way the desktop wires them.
     *
     * The bridge and the runner are the production classes; the engine behind the
     * runner is the test engine, because nothing in this file asks for a cycle — the
     * job of the catalogue does, through the fake repository, and that is the cycle this
     * file observes.
     */
    @Suppress("InjectDispatcher") // the backend runs its engine on real threads; a test dispatcher would not be it
    private suspend fun world(
        autoSyncEnabled: Boolean,
        blocking: Boolean = false,
    ): World {
        val fixture = DatabaseTestFixture.onDisk().also { fixtures += it }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        val autoCloseable = testScope(scope)

        val repository = TestSyncRepository()
        if (!blocking) repository.releaseTheCycle()
        val catalog = OneJobCatalog(SyncPushJob(repository))

        val adapter =
            KmpWorkManagerBackgroundWorkScheduler(
                catalog = catalog,
                database = fixture.database(),
                clock = clock,
                scope = scope,
                crashReporter = crashReporter,
                zone = TimeZone.UTC,
            ).also { schedulers += it }

        val workScheduler = JvmSyncWorkScheduler(adapter)
        val trigger = JvmSyncPeriodicTrigger(workScheduler)

        val auth = FakeSyncAuthRepository(Session.SignedOut)
        val profileRepository = FakeProfileRepository()
        val scopeProvider = AuthProfileSyncScopeProvider(auth, profileRepository)
        val state = FakeSyncStateRepository()
        val syncScope = SyncScope(ownerId = OWNER, profileId = ProfileId.default.value)
        state.setAutoSyncEnabled(syncScope, autoSyncEnabled)
        state.setScheduledInterval(syncScope, INTERVAL)

        val engine =
            buildTestSyncEngine(
                api = FakeSyncApiClient(),
                authRepository = auth,
                scope = autoCloseable,
                scopeProvider = scopeProvider,
                stateRepository = state,
            )
        val runner =
            SyncRunner(
                engine = engine,
                coordinator = SyncCoordinator(runCycle = { SyncOutcome.NothingToDo }, scope = autoCloseable),
                periodicTrigger = trigger,
                authRepository = auth,
                stateRepository = state,
                scopeProvider = scopeProvider,
                scope = autoCloseable,
            )
        val bridge =
            SyncAuthBridge(
                authRepository = auth,
                scheduler = workScheduler,
                scope = autoCloseable,
            )
        return World(
            adapter = adapter,
            repository = repository,
            auth = auth,
            state = state,
            scope = syncScope,
            bridge = bridge,
            runner = runner,
        ).also { worlds += it }
    }

    /** The state the tests read: the pieces, and the registrations of the backend. */
    private class World(
        val adapter: KmpWorkManagerBackgroundWorkScheduler,
        val repository: TestSyncRepository,
        val auth: FakeSyncAuthRepository,
        val state: FakeSyncStateRepository,
        val scope: SyncScope,
        val bridge: SyncAuthBridge,
        val runner: SyncRunner,
    ) {
        /** Every registration the backend holds for the sync job. */
        suspend fun rows(): List<QueriedTask> = adapter.registrationsOf(SyncPushJob.ID)

        /** The registrations of the periodic chain — the immediate run is not one. */
        suspend fun chainRows(): List<QueriedTask> = rows().filter { it.id != IMMEDIATE_ID }

        /** The chain registrations that are armed right now. */
        suspend fun armedChains(): List<QueriedTask> = chainRows().filter { it.state.kind == TaskState.Kind.ENQUEUED }
    }

    /** A catalogue with one job: the sync job, under the id the scheduler addresses. */
    private class OneJobCatalog(private val job: BackgroundJob) : BackgroundJobCatalog {
        override fun find(jobId: String): BackgroundJob? = job.takeIf { it.id == jobId }

        override fun all(): List<BackgroundJob> = listOf(job)
    }

    /**
     * A repository whose cycle ends only when the test says so.
     *
     * The work that the backend runs is the whole cycle, so a cycle that is held still
     * is a work that is running and cannot finish. That is what tells a *cancelled*
     * registration from an *idle* one: a registration whose work is held still stays
     * armed until something cancels it, and the cancellation of the periodic schedule is
     * the only thing that can.
     */
    private class TestSyncRepository : FakeSyncRepository() {
        private val release = CompletableDeferred<Unit>()

        /** The cycles that ran to the end. */
        var completedCycles = 0
            private set

        /** Lets the cycle finish. */
        fun releaseTheCycle() {
            release.complete(Unit)
        }

        override suspend fun syncOnce(): SyncOutcome {
            syncOnceCallCount++
            release.await()
            completedCycles++
            return syncOnceResult.getOrThrow()
        }
    }
    // ─── Waiting for the state, never for a second ───────────────────────────

    /** Waits until the push has run [atLeast] times. */
    private suspend fun awaitCycles(
        world: World,
        atLeast: Int,
    ) = withTimeout(RUN_TIMEOUT) {
        while (world.repository.syncOnceCallCount < atLeast) {
            delay(POLL_MILLIS)
        }
    }

    /** Waits until a periodic chain is armed, and answers it. */
    private suspend fun awaitArmedChain(world: World): List<QueriedTask> =
        withTimeout(RUN_TIMEOUT) {
            while (world.armedChains().isEmpty()) {
                delay(POLL_MILLIS)
            }
            world.armedChains()
        }

    /**
     * Waits until the chain that was armed is over.
     *
     * "Nothing is armed" is proved by the state of the registration that was: a
     * registration the backend cancelled is in a state it does not leave.
     */
    private suspend fun awaitCancelledChain(world: World) =
        withTimeout(RUN_TIMEOUT) {
            while (world.chainRows().none { it.state.kind == TaskState.Kind.CANCELLED }) {
                delay(POLL_MILLIS)
            }
        }

    /** Waits until the immediate run is over, and answers it. */
    private suspend fun awaitSettledImmediate(world: World): QueriedTask {
        val settled =
            withTimeout(RUN_TIMEOUT) {
                var immediate: QueriedTask? = null
                while (immediate == null || immediate.state.kind == TaskState.Kind.ENQUEUED ||
                    immediate.state.kind == TaskState.Kind.RUNNING
                ) {
                    delay(POLL_MILLIS)
                    immediate = world.rows().firstOrNull { it.id == IMMEDIATE_ID }
                }
                immediate
            }
        return requireNotNull(settled) { "the immediate run was never registered: ${world.rows()}" }
    }

    private fun signedIn() = Session.SignedIn(UserId(OWNER), "owner@example.com", "access", "refresh")

    private companion object {
        /** The owner the session and the scope share. */
        const val OWNER: String = "owner-1"

        /** The id of the immediate run of the sync job. */
        const val IMMEDIATE_ID: String = "bg-sync-push@ondemand@0@first"

        /** The interval the periodic schedule is armed with. */
        val INTERVAL: Duration = Duration.parse("1h")

        /** How long a wait for the backend's own state may take. */
        val RUN_TIMEOUT: Duration = Duration.parse("30s")

        /** How often the state of the backend is read while waiting for it. */
        const val POLL_MILLIS: Long = 50
    }
}
