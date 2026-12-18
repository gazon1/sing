package com.singularity.todo.core.sync

import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Characterization for REQ-OS-033 in the separate shelf visibility change. */
@Tag("slow")
@Tag("slow:data")
class SyncShelfVisibilityTest {
    @Test
    fun `a cycle with a newly shelved patch still reports idle`() =
        runTest {
            SyncReliabilityFixture().use { fixture ->
                fixture.seed()
                val active = SyncReliabilitySeed.defaultScope
                val row = SyncReliabilitySeed.patch(active, attempts = SyncWorkBudget.patchMaxAttempts - 1)
                fixture.db.syncOutboxDao().insert(row)
                val api =
                    FakeSyncApiClient(
                        pushResponse =
                            BatchPushResponse(
                                listOf(PatchResult(row.patchId, ok = false, error = "server busy")),
                            ),
                    )
                fixture.engine(this, api, MutableClock()).use { engine ->
                    val outcome = assertIs<SyncOutcome.Completed>(engine.syncOnce())
                    assertEquals(1, outcome.push.getOrThrow().failed)
                    assertTrue(outcome.pull.isSuccess)
                    assertEquals(SyncEngineStatus.Idle, engine.status.value)
                    assertTrue(engine.lastPush.value?.isSuccess == true)
                    assertTrue(engine.lastPull.value?.isSuccess == true)
                }
                assertEquals(
                    row.patchId,
                    fixture.db
                        .syncDeadLetterDao()
                        .getAll()
                        .single()
                        .patchId,
                )
            }
        }
}
