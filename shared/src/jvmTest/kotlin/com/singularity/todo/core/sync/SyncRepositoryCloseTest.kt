package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.sync.work.FakeHlcFactory
import com.singularity.todo.core.sync.work.FakeSyncWorkScheduler
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * The repository's close contract: closing the facade closes the coordinator it owns.
 *
 * [SyncRepository] is an [AutoCloseable], and [SyncRepositoryImpl] holds a
 * [SyncCoordinator] that has a lifecycle of its own: a trigger channel, a consumer
 * coroutine and a sentinel that releases the waiters. Closing the facade used to stop
 * the periodic driver and nothing else, so the channel stayed open, the consumer
 * stayed alive, and a request that arrived after the close could still start a cycle
 * through a facade that was supposed to be shut.
 *
 * The coordinator's own close contract is proven in [SyncCoordinatorCoalescingTest].
 * What is proven here is the seam: that the repository's close reaches it.
 */
@Tag("fast")
class SyncRepositoryCloseTest {
    @Test
    fun `closing the repository stops the coordinator from running a cycle`() =
        runTest {
            val fixture = fixture()

            fixture.repository.close()
            runCurrent()

            // The facade is closed, so a request through it must not start work.
            val outcome = fixture.repository.syncOnce()

            assertIs<SyncOutcome.NothingToDo>(outcome)
            assertEquals(0, fixture.cycles.started, "a closed repository still ran a cycle")
        }

    @Test
    fun `closing the repository releases a request that is waiting`() =
        runTest {
            val fixture = fixture()
            fixture.cycles.hold = true

            val waiter = async { fixture.repository.syncOnce() }
            runCurrent()
            assertEquals(1, fixture.cycles.started, "the cycle should be in flight")
            assertTrue(!waiter.isCompleted, "the request was answered before the close")

            fixture.repository.close()
            runCurrent()

            // Without the coordinator's close the request stays suspended forever:
            // the cycle it waits for is gated, and nothing releases it.
            assertTrue(waiter.isCompleted, "the close left a request waiting forever")
            assertIs<SyncOutcome.NothingToDo>(waiter.await())
        }

    @Test
    fun `a cycle that finishes after the close leaves the coordinator closed`() =
        runTest {
            val fixture = fixture()
            fixture.cycles.hold = true

            val waiter = async { fixture.repository.syncOnce() }
            runCurrent()
            assertEquals(1, fixture.cycles.started)

            fixture.repository.close()
            // The in-flight cycle completes *after* the close. Its completion must not
            // move the completed-cycle counter past the close sentinel, or a later
            // request would wait for a count that can never arrive.
            fixture.cycles.gate.complete(Unit)
            runCurrent()

            assertIs<SyncOutcome.NothingToDo>(waiter.await())
            assertIs<SyncOutcome.NothingToDo>(fixture.repository.syncOnce())
        }

    @Test
    fun `closing the repository twice is safe`() =
        runTest {
            val fixture = fixture()

            fixture.repository.close()
            fixture.repository.close()
            runCurrent()

            assertIs<SyncOutcome.NothingToDo>(fixture.repository.syncOnce())
            assertEquals(0, fixture.cycles.started, "a repeated close restarted work")
        }

    @Test
    fun `closing the repository stops the periodic sync`() =
        runTest {
            val fixture = fixture()
            val stopsBefore = fixture.trigger.stops

            fixture.repository.close()
            runCurrent()

            assertTrue(
                fixture.trigger.stops > stopsBefore,
                "closing the repository did not stop the periodic trigger",
            )
        }

    @Test
    fun `a cycle that finished before the close keeps the result it reported`() =
        runTest {
            val fixture = fixture()

            val outcome = fixture.repository.syncOnce()
            assertIs<SyncOutcome.Completed>(outcome)

            fixture.repository.close()
            runCurrent()

            // The close stops what comes next; it does not rewrite what the finished
            // cycle already reported to the caller that asked for it.
            assertIs<SyncOutcome.Completed>(outcome)
            assertIs<SyncOutcome.NothingToDo>(fixture.repository.syncOnce())
        }

    @Test
    fun `closing the repository leaves the queued work alone`() =
        runTest {
            val fixture = fixture()
            val queued =
                SyncOutboxEntity(
                    patchId = "patch-1",
                    ownerId = "owner-1",
                    profileId = "profile-1",
                    entityId = "task-1",
                    entityType = "task",
                    payload = "{}",
                    createdAt = 1L,
                )
            fixture.outboxDao.insert(queued)

            fixture.repository.close()
            runCurrent()

            // A closed facade stops the work; it does not throw the user's work away.
            assertEquals(listOf(queued), fixture.outboxDao.rows.toList())
        }

    // ── Infrastructure ──────────────────────────────────────────────────────

    /** A trigger that records what it was asked to do. */
    private class RecordingTrigger : SyncPeriodicTrigger {
        val started = mutableListOf<Duration>()
        var stops = 0

        override fun start(interval: Duration) {
            started += interval
        }

        override fun stop() {
            stops++
        }
    }

    /** Counts the cycles the coordinator runs, and can hold one in flight. */
    private class Cycles {
        var started = 0

        /** When set, a cycle waits for [gate] before it returns. */
        var hold = false

        val gate = CompletableDeferred<Unit>()

        suspend fun run(): SyncOutcome {
            started++
            if (hold) gate.await()
            return SyncOutcome.Completed(
                push = Result.success(PushSummary(0, 0, 0)),
                pull = Result.success(PullSummary(0, 0)),
            )
        }
    }

    private class Fixture(
        val repository: SyncRepositoryImpl,
        val cycles: Cycles,
        val trigger: RecordingTrigger,
        val outboxDao: FakeSyncOutboxDao,
    )

    /**
     * A repository wired the way the Koin module wires it: one coordinator, shared by
     * the runner and the facade, because that sharing is the point — the facade can
     * only close what it owns.
     */
    private fun TestScope.fixture(): Fixture {
        // A child of the test's background scope, so the runner's and the engine's
        // never-completing collectors are cancelled when the test ends instead of
        // leaving `runTest` waiting on them.
        val scope = testScope(backgroundScope)
        val shadow = FakeSyncShadowDao()
        val scopeProvider = FakeSyncScopeProvider(null)
        val state = FakeSyncStateRepository()
        val auth = FakeSyncAuthRepository(Session.SignedOut)
        val api = FakeSyncApiClient()
        val trigger = RecordingTrigger()
        val cycles = Cycles()
        val outboxDao = FakeSyncOutboxDao()
        val log = Logger.withTag("SyncRepositoryCloseTest")
        val engine =
            SyncEngine(
                log = log,
                api = api,
                authRepository = auth,
                idGenerator = SequentialIdGenerator(),
                stateRepository = state,
                scopeProvider = scopeProvider,
                shadowDao = shadow,
                patchBuilder = productionPatchBuilder(shadow),
                outboxService =
                    OutboxService(
                        outboxDao = outboxDao,
                        patchBuilder = productionPatchBuilder(shadow),
                        scopeProvider = scopeProvider,
                        engineState = SyncEngineState(log, NoOpCrashReportingPort()),
                        monoNow = { MutableClock().now().toEpochMilliseconds() },
                    ),
                _outboxDao = outboxDao,
                _deadLetterDao = FakeSyncDeadLetterDao(),
                syncAuthBridge = fakeSyncAuthBridge(auth),
                writerProvider = { fakeSyncDocumentWriter() },
                scheduler = FakeSyncWorkScheduler(),
                clock = MutableClock(),
                scope = scope,
                crashReporter = NoOpCrashReportingPort(),
                hlcFactory = FakeHlcFactory(),
            )
        val coordinator =
            SyncCoordinator(
                runCycle = { cycles.run() },
                scope = scope,
            )
        val runner =
            SyncRunner(
                engine = engine,
                coordinator = coordinator,
                periodicTrigger = trigger,
                authRepository = auth,
                stateRepository = state,
                scopeProvider = scopeProvider,
                scope = scope,
            )
        return Fixture(
            repository =
                SyncRepositoryImpl(
                    engine = engine,
                    runner = runner,
                    coordinator = coordinator,
                    api = api,
                    authRepository = auth,
                ),
            cycles = cycles,
            trigger = trigger,
            outboxDao = outboxDao,
        )
    }
}
