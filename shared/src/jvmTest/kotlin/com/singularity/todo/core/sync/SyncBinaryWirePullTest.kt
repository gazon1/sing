package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.binary.ProtobufSyncApiClient
import com.singularity.todo.core.sync.work.FakeHlcFactory
import com.singularity.todo.sync.proto.v1.toValueOrNull
import com.singularity.todo.test.fakes.RecordingCrashReportingPort
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import com.singularity.todo.sync.proto.v1.EventEnvelope as ProtoEventEnvelope
import com.singularity.todo.sync.proto.v1.EventType as ProtoEventType
import com.singularity.todo.sync.proto.v1.PullResponse as ProtoPullResponse

/**
 * The pull guarantee, over the binary wire.
 *
 * ## What is being claimed
 *
 * That an event this build cannot read stops the pull over the second wire
 * exactly as it stops it over the first: the readable prefix is applied, the
 * cursor holds before the event that could not be read, and the pull ends with
 * the code that says the app is too old.
 *
 * ## Why the wire matters here
 *
 * The violation carries the position of the row it is about, and the position
 * is what the cursor holds before. Over the binary wire that position is a
 * number in the contract, read by a mapper that has to recognise an unknown
 * entity type and turn it into a violation rather than into an event. A mapper
 * that dropped the position would apply the whole page and move the cursor past
 * the event the app could not read - which is the defect the whole rule exists
 * to prevent.
 */
@Tag("fast")
class SyncBinaryWirePullTest {
    private val clock = MutableClock()
    private val log = Logger.withTag("SyncBinaryWirePullTest")
    private val scope = SyncScope("owner-1", "profile-1")

    @Test
    fun `an event this build cannot read holds the cursor over the binary wire`() =
        runTest {
            val applied = mutableListOf<Long>()
            val page =
                ProtoPullResponse(
                    events =
                        listOf(
                            event(lsn = 2, entityId = "task-2", entityType = "task"),
                            event(lsn = 3, entityId = "future-1", entityType = "future_type"),
                        ),
                    next_lsn = 5L,
                    has_more = false,
                )
            val transport = SyncBinaryWireTransport(page = page)
            val reporter = RecordingCrashReportingPort()
            val state = SyncEngineState(log, reporter)
            val stateRepo = FakeSyncStateRepository()
            val auth = FakeSyncAuthRepository(Session.SignedIn(UserId("owner-1"), "t@x.com", "a", "r"))
            val phaseScope = testScope(backgroundScope)
            val phase =
                PullPhase(
                    api = ProtobufSyncApiClient(transport),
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

            assertEquals(listOf(2L), applied, "the readable prefix of the page is applied")
            assertEquals(2L, stateRepo.lastLsn(scope), "the cursor holds before the unknown event")
            assertEquals(
                "sync.unsupported_event",
                assertIs<AppError.Network>(result.error).code,
            )
            assertTrue(
                reporter.reports.any { it.second == "sync.unknown_entity_type" },
                "the protocol violation is visible in diagnostics",
            )
            phaseScope.close()
        }

    /** One event of the feed, as the contract carries it. */
    private fun event(
        lsn: Long,
        entityId: String,
        entityType: String,
    ): ProtoEventEnvelope =
        ProtoEventEnvelope(
            server_lsn = lsn,
            entity_id = entityId,
            entity_type = entityType,
            event_type = ProtoEventType.EVENT_TYPE_UPDATED,
            document = buildJsonObject { put("title", entityId) }.toValueOrNull(),
            profile_id = scope.profileId,
        )
}
