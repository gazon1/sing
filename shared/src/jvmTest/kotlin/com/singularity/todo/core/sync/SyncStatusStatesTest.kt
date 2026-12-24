package com.singularity.todo.core.sync

import com.singularity.todo.core.error.AppError
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@Tag("slow")
@Tag("slow:data")
class SyncStatusStatesTest {
    @Test
    fun `a failed transport is reported as no connection`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val api =
                    FakeSyncApiClient().apply {
                        failWith = AppError.Network("offline", code = "sync.network_failed")
                    }
                val engine = fixture.engine(this, api, MutableClock())
                engine.syncOnce()
                assertEquals(SyncEngineStatus.NoConnection, engine.status.value)
                assertFalse(engine.status.value.isSuccess())
            }
        }

    @Test
    fun `a change the server could not take yet leaves an observable unsent change`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val accepted = SyncReliabilitySeed.patch(scope, "accepted")
                val refused = SyncReliabilitySeed.patch(scope, "refused")
                fixture.db.syncOutboxDao().insertAll(listOf(accepted, refused))
                val api =
                    FakeSyncApiClient(
                        BatchPushResponse(
                            listOf(
                                PatchResult(accepted.patchId, ok = true),
                                PatchResult(refused.patchId, ok = false, error = "busy"),
                            ),
                        ),
                    )
                val clock = MutableClock()
                val engine = fixture.engine(this, api, clock, active = scope)
                val outcome = assertIs<SyncOutcome.Completed>(engine.syncOnce())
                assertEquals(1, outcome.push.getOrThrow().succeeded)
                assertEquals(1, outcome.push.getOrThrow().failed)
                assertEquals(1, fixture.db.syncOutboxDao().countForOwner(scope.ownerId))
                assertFalse(engine.status.value.isSuccess())
                assertEquals(
                    SyncEngineStatus.Pending,
                    engine.status.value,
                    "a change that could not be sent yet is pending, not refused",
                )
                assertEquals(1, outcome.push.getOrThrow().pending)
                assertNull(
                    fixture.db
                        .syncStateDao()
                        .get(scope.ownerId, scope.profileId)
                        ?.lastSuccessfulSyncAt,
                )
                clock.advanceBy(SyncWorkBudget.patchRetryPolicy.delayFor(1))
                api.pushResponses += BatchPushResponse(listOf(PatchResult(refused.patchId, ok = true)))
                val recovered = assertIs<SyncOutcome.Completed>(engine.syncOnce())
                assertEquals(0, recovered.push.getOrThrow().pending)
                assertEquals(SyncEngineStatus.Idle, engine.status.value)
                assertNotNull(
                    fixture.db
                        .syncStateDao()
                        .get(scope.ownerId, scope.profileId)
                        ?.lastSuccessfulSyncAt,
                )
            }
        }

    @Test
    fun `a queued change waiting for its next attempt does not report a successful sync`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val scope = SyncReliabilitySeed.liveScope
                val clock = MutableClock()
                fixture.db.syncOutboxDao().insert(
                    SyncReliabilitySeed.patch(scope).copy(
                        nextAttemptAt =
                            clock.millis + 100,
                    ),
                )
                val engine = fixture.engine(this, FakeSyncApiClient(), clock, active = scope)
                engine.syncOnce()
                assertEquals(SyncEngineStatus.Pending, engine.status.value)
                assertNull(
                    fixture.db
                        .syncStateDao()
                        .get(scope.ownerId, scope.profileId)
                        ?.lastSuccessfulSyncAt,
                )
            }
        }
}
