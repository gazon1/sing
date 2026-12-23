package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.sync.work.FakeHlcFactory
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * The pull cursor must not advance past an event this build cannot read (#3760).
 *
 * ## What was wrong
 *
 * An event that a newer client wrote — a protocol version this build does not speak,
 * or a payload it cannot decode — was reported as `Skipped`, and `Skipped` advances
 * the cursor. The event was consumed: the client that wrote it believes it succeeded,
 * so nothing sends it again, and the row was never written on this device. The pull
 * reported success while a change was dropped on the floor.
 *
 * ## What the cursor does now
 *
 * The cursor holds at the event. The server still holds it, so the next pull is
 * offered it again, and a build that *can* read it applies it then. The wedge is the
 * trade: it is loud (the pull fails with `sync.unsupported_event`) and reversible,
 * where a silent loss is neither.
 *
 * The tests below cover the parts of that promise that can be broken independently:
 * that the cursor holds, that the events after it are not applied, that the event is
 * offered again (restart), that a build that can read it applies it (update), that a
 * transient storage failure is a different thing with a different code, that a
 * cancelled pull writes no cursor, and that a server-filtered window still pages.
 */
@Tag("fast")
class PullCursorHoldsAtUnreadableEventTest {
    private val clock = MutableClock()
    private val log = Logger.withTag("PullCursorHoldsAtUnreadableEventTest")
    private val scope = SyncScope("owner-hold", "profile-1")

    /** What the handler did with each event, and in which order. */
    private class Recorder {
        val applied = mutableListOf<Long>()

        /** The outcome the handler gives an event; changed to model a different build. */
        var outcomeFor: (SyncEvent) -> ApplyOutcome = { ApplyOutcome.Applied }

        val handler =
            EntityApply { event ->
                val outcome = outcomeFor(event)
                if (outcome is ApplyOutcome.Applied) applied += event.serverLsn
                outcome
            }
    }

    private fun TestScope.phase(
        api: SyncApiClient,
        recorder: Recorder,
        stateRepository: FakeSyncStateRepository = FakeSyncStateRepository(),
    ): Pair<PullPhase, AutoCloseableCoroutineScope> {
        val phaseScope = testScope(this)
        val state = SyncEngineState(log, NoOpCrashReportingPort())
        val phase =
            PullPhase(
                api = api,
                authRepository =
                    FakeSyncAuthRepository(
                        Session.SignedIn(UserId("owner-hold"), "a@x.com", "access", "refresh"),
                    ),
                stateRepository = stateRepository,
                clock = clock,
                scopeProvider = FakeSyncScopeProvider(scope),
                phases = state.phases,
                getHandlers = { mapOf(DocType.Task to recorder.handler) },
                scope = phaseScope,
                hlcFactory = FakeHlcFactory(),
                deadLetterDao = FakeSyncDeadLetterDao(),
                shadowDao = FakeSyncShadowDao(),
            )
        return phase to phaseScope
    }

    private fun event(lsn: Long) =
        syncEvent {
            serverLsn = lsn
            entityId = "e-$lsn"
            entityType = DocType.Task
            eventType = SyncEventType.CREATED
            data = JsonObject(mapOf("title" to JsonPrimitive("t")))
        }

    // ── The cursor holds ──────────────────────────────────────────────────

    @Test
    fun `an event this build cannot read holds the cursor at the last applied event`() =
        runTest {
            val recorder = Recorder()
            recorder.outcomeFor = { event ->
                if (event.serverLsn == 10L) {
                    ApplyOutcome.Unsupported("protocol version 99 is newer than 1")
                } else {
                    ApplyOutcome.Applied
                }
            }
            val api = FakeSyncApiClient(pullEvents = listOf(event(5), event(10), event(20)))
            val state = FakeSyncStateRepository()
            val (phase, phaseScope) = phase(api, recorder, state)

            val result = phase.pull(scope, sinceLsn = 0)
            phaseScope.close()

            val failed = assertIs<PhaseResult.Failed<PullSummary>>(result)
            assertEquals("sync.unsupported_event", assertIs<AppError.Network>(failed.error).code)
            assertEquals(5L, state.lastLsn(scope), "the cursor holds at the last event that was applied")
            assertEquals(listOf(5L), recorder.applied, "the event after the unreadable one is not applied")
        }

    @Test
    fun `the events after the unreadable one are not applied`() =
        runTest {
            val recorder = Recorder()
            recorder.outcomeFor = { event ->
                if (event.serverLsn == 10L) ApplyOutcome.Unsupported("unreadable") else ApplyOutcome.Applied
            }
            val api = FakeSyncApiClient(pullEvents = listOf(event(5), event(10), event(20), event(30)))
            val (phase, phaseScope) = phase(api, recorder)

            phase.pull(scope, sinceLsn = 0)
            phaseScope.close()

            assertEquals(listOf(5L), recorder.applied, "nothing after the unreadable event is applied")
        }

    // ── Restart and update ────────────────────────────────────────────────

    @Test
    fun `the unreadable event is offered again on the next pull`() =
        runTest {
            val recorder = Recorder()
            recorder.outcomeFor = { event ->
                if (event.serverLsn == 10L) ApplyOutcome.Unsupported("unreadable") else ApplyOutcome.Applied
            }
            val api = FakeSyncApiClient(pullEvents = listOf(event(5), event(10), event(20)))
            val state = FakeSyncStateRepository()
            val (phase, phaseScope) = phase(api, recorder, state)

            phase.pull(scope, sinceLsn = 0)
            phaseScope.close()
            assertEquals(5L, state.lastLsn(scope))

            // The server still holds the event, so the next pull — from the cursor the
            // pull left behind — is offered it again.
            val second = FakeSyncApiClient(pullEvents = listOf(event(5), event(10), event(20)))
            val (phase2, phaseScope2) = phase(second, recorder)

            val result = phase2.pull(scope, sinceLsn = state.lastLsn(scope))
            phaseScope2.close()

            assertEquals(5L, second.pullCalls.last().second, "the pull asks from the cursor it left behind")
            val failed = assertIs<PhaseResult.Failed<PullSummary>>(result)
            assertEquals(
                "sync.unsupported_event",
                assertIs<AppError.Network>(failed.error).code,
                "the same event was offered again, and held again",
            )
            assertEquals(listOf(5L), recorder.applied, "nothing new was applied")
        }

    @Test
    fun `a build that can read the event applies it and the cursor moves on`() =
        runTest {
            val recorder = Recorder()
            recorder.outcomeFor = { event ->
                if (event.serverLsn == 10L) ApplyOutcome.Unsupported("unreadable") else ApplyOutcome.Applied
            }
            val api = FakeSyncApiClient(pullEvents = listOf(event(5), event(10), event(20)))
            val state = FakeSyncStateRepository()
            val (phase, phaseScope) = phase(api, recorder, state)

            phase.pull(scope, sinceLsn = 0)
            phaseScope.close()
            assertEquals(5L, state.lastLsn(scope))

            // The app is updated: the build now reads the protocol the event was
            // written in. The same server still holds the event, and the same cursor
            // asks for it again.
            recorder.outcomeFor = { ApplyOutcome.Applied }
            val upgraded = FakeSyncApiClient(pullEvents = listOf(event(5), event(10), event(20)))
            val (phase2, phaseScope2) = phase(upgraded, recorder, state)

            val result = phase2.pull(scope, sinceLsn = state.lastLsn(scope))
            phaseScope2.close()

            assertIs<PhaseResult.Ok<PullSummary>>(result)
            assertEquals(
                listOf(5L, 10L, 20L),
                recorder.applied,
                "the upgraded build applies the event it could not read",
            )
            assertEquals(20L, state.lastLsn(scope), "the cursor moves past the event that was held")
        }

    // ── A transient failure is a different thing ──────────────────────────

    @Test
    fun `a storage failure holds the cursor under the per-event code`() =
        runTest {
            val recorder = Recorder()
            recorder.outcomeFor = { event ->
                if (event.serverLsn == 10L) {
                    ApplyOutcome.Failed("the write did not happen: disk full")
                } else {
                    ApplyOutcome.Applied
                }
            }
            val api = FakeSyncApiClient(pullEvents = listOf(event(5), event(10), event(20)))
            val state = FakeSyncStateRepository()
            val (phase, phaseScope) = phase(api, recorder, state)

            val result = phase.pull(scope, sinceLsn = 0)
            phaseScope.close()

            val failed = assertIs<PhaseResult.Failed<PullSummary>>(result)
            assertEquals("sync.pull_stalled", assertIs<AppError.Persistence>(failed.error).code)
            assertEquals(5L, state.lastLsn(scope), "a failed write holds the cursor too")
        }

    @Test
    fun `a cancelled pull leaves the cursor where it was`() =
        runTest {
            val recorder = Recorder()
            recorder.outcomeFor = { event ->
                if (event.serverLsn == 10L) throw CancellationException("the pull was cancelled")
                ApplyOutcome.Applied
            }
            val api = FakeSyncApiClient(pullEvents = listOf(event(5), event(10), event(20)))
            val state = FakeSyncStateRepository()
            val (phase, phaseScope) = phase(api, recorder, state)

            assertFailsWith<CancellationException> { phase.pull(scope, sinceLsn = 0) }
            phaseScope.close()

            assertEquals(0L, state.lastLsn(scope), "a cancelled pull writes no cursor")
            assertEquals(listOf(5L), recorder.applied)
        }

    // ── A server-filtered window still pages ──────────────────────────────

    @Test
    fun `a window the server filtered for this client still moves the cursor`() =
        runTest {
            // The server scanned rows this client does not support and answered with
            // the ones it does — the cursor may move to the end of the window the
            // server scanned, so a client that never receives a type it does not know
            // is not pinned by them.
            val recorder = Recorder()
            val api =
                object : FakeSyncApiClient() {
                    override suspend fun getEventsSincePage(
                        sinceLsn: Long,
                        limit: Int,
                        capabilities: Set<DocType>,
                    ): SyncEventsPage =
                        SyncEventsPage(
                            events = listOf(event(10)),
                            nextLsn = 40,
                            hasMore = false,
                        )
                }
            val state = FakeSyncStateRepository()
            val (phase, phaseScope) = phase(api, recorder, state)

            val result = phase.pull(scope, sinceLsn = 0)
            phaseScope.close()

            assertIs<PhaseResult.Ok<PullSummary>>(result)
            assertEquals(
                40L,
                state.lastLsn(scope),
                "the cursor moves to the end of the window the server scanned",
            )
            assertEquals(listOf(10L), recorder.applied)
        }
}
