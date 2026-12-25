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
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The pull as a pipeline: fetch, validate, apply, commit.
 *
 * ## What this file is for
 *
 * The stages of the pull used to be one loop, and the rules that governed them were
 * checked only through the cursor a pull left behind. That is enough to say *that*
 * the pull stopped, and not enough to say *why* — and the reasons are exactly the
 * ones that matter: a position the server offered must not carry the cursor past an
 * event the pull could not deal with, and an event the pull could not deal with must
 * be offered again rather than skipped.
 *
 * So each rule is asserted on its own here, against the cursor and against what the
 * handler was actually asked to apply.
 */
@Tag("fast")
class PullPhaseStagesTest {
    private val clock = MutableClock()
    private val log = Logger.withTag("PullPhaseStagesTest")
    private val testScopeObj = SyncScope("owner-stages", "profile-1")

    /**
     * A transport that answers by position.
     *
     * Keyed by position rather than scripted in order, because the position the pull
     * asks for is the thing under test: a transport that answers in order would hide
     * a pull that asked for the wrong position.
     */
    private class PagesByPositionApi(private val pages: Map<Long, SyncEventsPage>) : SyncApiClient {
        val asked = mutableListOf<Long>()

        override var onBeforeResponseLoop: (
            MutableList<SyncOutboxEntity>,
            BatchPushResponse,
        ) -> Unit = { _, _ -> }

        override suspend fun batchPush(request: BatchPushRequest): BatchPushResponse = BatchPushResponse(emptyList())

        override suspend fun getEventsSince(
            sinceLsn: Long,
            limit: Int,
        ): List<SyncEvent> = emptyList()

        override suspend fun getEventsSincePage(
            sinceLsn: Long,
            limit: Int,
            capabilities: Set<DocType>,
        ): SyncEventsPage {
            asked.add(sinceLsn)
            return pages[sinceLsn]
                ?: SyncEventsPage(events = emptyList(), nextLsn = sinceLsn, hasMore = false)
        }

        override suspend fun testConnection(): Result<Unit> = Result.success(Unit)

        override suspend fun getRemoteConfig(): kotlinx.serialization.json.JsonObject? = null
    }

    /** The events the handler was asked to apply, in order. */
    private val applied = mutableListOf<Long>()

    private fun event(lsn: Long) =
        syncEvent {
            serverLsn = lsn
            entityType = DocType.Task
            entityId = "task-$lsn"
            data = jsonObject("id" to "task-$lsn")
        }

    private fun TestScope.phase(
        api: SyncApiClient,
        stateRepo: FakeSyncStateRepository,
        handler: EntityApply,
    ): Pair<PullPhase, AutoCloseableCoroutineScope> {
        val phaseScope = testScope(this)
        val phase =
            PullPhase(
                api = api,
                authRepository =
                    FakeSyncAuthRepository(
                        Session.SignedIn(UserId("owner-stages"), "t@x.com", "access", "refresh"),
                    ),
                stateRepository = stateRepo,
                clock = clock,
                scopeProvider = FakeSyncScopeProvider(testScopeObj),
                phases = SyncEngineState(log, NoOpCrashReportingPort()).phases,
                getHandlers = { mapOf(DocType.Task to handler) },
                scope = phaseScope,
                hlcFactory = FakeHlcFactory(),
                deadLetterDao = FakeSyncDeadLetterDao(),
                shadowDao = FakeSyncShadowDao(),
            )
        return phase to phaseScope
    }

    @Test
    fun `the position the server offered does not carry the cursor past a blocked event`() =
        runTest {
            // The server says the next position is 3. The pull could not deal with the
            // event at 2, so the cursor belongs at 1 — the last event it actually
            // dealt with. A cursor at 3 would say the event at 2 was dealt with, and
            // it was not.
            applied.clear()
            val api =
                PagesByPositionApi(
                    mapOf(
                        0L to
                            SyncEventsPage(
                                events = listOf(event(1), event(2), event(3)),
                                nextLsn = 3,
                                hasMore = false,
                            ),
                    ),
                )
            val stateRepo = FakeSyncStateRepository()
            val (phase, phaseScope) =
                phase(
                    api = api,
                    stateRepo = stateRepo,
                    handler =
                        EntityApply { event ->
                            when (event.entityId) {
                                "task-2" -> {
                                    ApplyOutcome.Unsupported("this build cannot read the payload")
                                }

                                else -> {
                                    applied += event.serverLsn
                                    ApplyOutcome.Applied
                                }
                            }
                        },
                )

            val result = phase.pull(testScopeObj, sinceLsn = 0)
            advanceUntilIdle()
            phaseScope.close()

            val failed = assertIs<PhaseResult.Failed<PullSummary>>(result)
            assertEquals("sync.unsupported_event", assertIs<AppError>(failed.error).code)
            assertEquals(
                listOf(1L),
                applied,
                "the event behind the blocked one is not applied, and the blocked one is not either",
            )
            assertEquals(
                1L,
                stateRepo.get(testScopeObj).lastLsn,
                "the cursor stops at the last event the pull dealt with",
            )
        }

    @Test
    fun `the pull asks for the next page from the position the last page carried`() =
        runTest {
            applied.clear()
            val api =
                PagesByPositionApi(
                    mapOf(
                        0L to SyncEventsPage(events = listOf(event(1), event(2)), nextLsn = 2, hasMore = true),
                        2L to SyncEventsPage(events = listOf(event(3)), nextLsn = 3, hasMore = false),
                    ),
                )
            val stateRepo = FakeSyncStateRepository()
            val (phase, phaseScope) =
                phase(
                    api = api,
                    stateRepo = stateRepo,
                    handler =
                        EntityApply { event ->
                            applied += event.serverLsn
                            ApplyOutcome.Applied
                        },
                )

            val result = phase.pull(testScopeObj, sinceLsn = 0)
            advanceUntilIdle()
            phaseScope.close()

            assertIs<PhaseResult.Ok<PullSummary>>(result)
            assertEquals(listOf(0L, 2L), api.asked, "the second page is asked for from where the first one ended")
            assertEquals(listOf(1L, 2L, 3L), applied)
            assertEquals(3L, stateRepo.get(testScopeObj).lastLsn)
        }

    @Test
    fun `a page that carries nothing but a position moves the cursor to that position`() =
        runTest {
            // A server that filtered everything out for this client still moves the
            // cursor: the window between the two positions holds nothing this client
            // can read, and asking for it again would only ask for it again.
            applied.clear()
            val api =
                PagesByPositionApi(
                    mapOf(0L to SyncEventsPage(events = emptyList(), nextLsn = 7, hasMore = false)),
                )
            val stateRepo = FakeSyncStateRepository()
            val (phase, phaseScope) =
                phase(
                    api = api,
                    stateRepo = stateRepo,
                    handler = EntityApply { ApplyOutcome.Applied },
                )

            val result = phase.pull(testScopeObj, sinceLsn = 0)
            advanceUntilIdle()
            phaseScope.close()

            assertIs<PhaseResult.Ok<PullSummary>>(result)
            assertEquals(7L, stateRepo.get(testScopeObj).lastLsn)
        }

    @Test
    fun `an event the pull could not apply is offered again on the next pull`() =
        runTest {
            // The event is not consumed, so the server still holds it and offers it
            // again — at the cursor the pull left behind.
            applied.clear()
            val api =
                PagesByPositionApi(
                    mapOf(
                        0L to SyncEventsPage(events = listOf(event(1), event(2)), nextLsn = 2, hasMore = false),
                        1L to SyncEventsPage(events = listOf(event(2)), nextLsn = 2, hasMore = false),
                    ),
                )
            val stateRepo = FakeSyncStateRepository()
            val (phase, phaseScope) =
                phase(
                    api = api,
                    stateRepo = stateRepo,
                    handler =
                        EntityApply { event ->
                            applied += event.serverLsn
                            if (event.entityId == "task-2") {
                                ApplyOutcome.Failed("the storage refused the write")
                            } else {
                                ApplyOutcome.Applied
                            }
                        },
                )

            val first = phase.pull(testScopeObj, sinceLsn = 0)
            advanceUntilIdle()
            val cursor = stateRepo.get(testScopeObj).lastLsn

            val second = phase.pull(testScopeObj, sinceLsn = cursor)
            advanceUntilIdle()
            phaseScope.close()

            assertIs<PhaseResult.Failed<PullSummary>>(first)
            assertIs<PhaseResult.Failed<PullSummary>>(second)
            assertEquals(1L, cursor, "the cursor holds before the event that could not be applied")
            assertEquals(
                listOf(1L, 2L, 2L),
                applied,
                "the blocked event is offered again, and the pull tries it again",
            )
            assertEquals(listOf(0L, 1L), api.asked, "the second pull starts from the cursor the first one left")
        }
}
