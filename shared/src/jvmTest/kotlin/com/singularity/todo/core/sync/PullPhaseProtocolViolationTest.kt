package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.work.FakeHlcFactory
import com.singularity.todo.test.fakes.RecordingCrashReportingPort
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Tag("fast")
class PullPhaseProtocolViolationTest {
    private val clock = MutableClock()
    private val log = Logger.withTag("PullPhaseProtocolViolationTest")
    private val scope = SyncScope("owner-1", "profile-1")

    private class PageApi(private val page: SyncEventsPage) : FakeSyncApiClient() {
        override suspend fun getEventsSincePage(
            sinceLsn: Long,
            limit: Int,
            capabilities: Set<DocType>,
        ): SyncEventsPage = page
    }

    @Test
    fun `an unknown event is reported and blocks later events on the same page`() =
        runTest {
            val applied = mutableListOf<Long>()
            val event =
                syncEvent {
                    serverLsn = 2
                    entityId = "task-2"
                    entityType = DocType.Task
                    profileId = "profile-1"
                }
            val violation =
                SyncProtocolViolation(
                    serverLsn = 3,
                    entityTypeKey = "future_type",
                    entityId = "future-1",
                    reason = "unknown type future_type",
                )
            val page =
                SyncEventsPage(
                    events = listOf(event, event.copy(serverLsn = 4)),
                    nextLsn = 5,
                    hasMore = false,
                    protocolViolations = listOf(violation),
                )
            val reporter = RecordingCrashReportingPort()
            val state = SyncEngineState(log, reporter)
            val stateRepo = FakeSyncStateRepository()
            val auth = FakeSyncAuthRepository(Session.SignedIn(UserId("owner-1"), "t@x.com", "a", "r"))
            val phaseScope = testScope(backgroundScope)
            val phase =
                PullPhase(
                    api = PageApi(page),
                    authRepository = auth,
                    stateRepository = stateRepo,
                    clock = clock,
                    scopeProvider = FakeSyncScopeProvider(scope),
                    phases = state.phases,
                    getHandlers = {
                        mapOf(
                            DocType.Task to
                                EntityApply { syncEvent ->
                                    applied += syncEvent.serverLsn
                                    ApplyOutcome.Applied
                                },
                        )
                    },
                    scope = phaseScope,
                    hlcFactory = FakeHlcFactory(),
                    deadLetterDao = FakeSyncDeadLetterDao(),
                    shadowDao = FakeSyncShadowDao(),
                )

            val result = assertIs<PhaseResult.Failed<PullSummary>>(phase.pull(scope, sinceLsn = 0))

            assertEquals(listOf(2L), applied, "known event on the page is still applied")
            assertEquals(2L, stateRepo.lastLsn(scope), "the cursor holds before the unknown event")
            assertEquals(
                "sync.unsupported_event",
                assertIs<com.singularity.todo.core.error.AppError.Network>(result.error).code,
            )
            assertTrue(
                reporter.reports.any { it.second == "sync.unknown_entity_type" },
                "the protocol violation is visible in diagnostics",
            )
            phaseScope.close()
        }
}
