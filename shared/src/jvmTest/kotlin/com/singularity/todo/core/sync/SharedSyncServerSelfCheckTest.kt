@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.sync

import com.singularity.todo.test.fakes.SharedSyncServer
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The transport check: a push on one device reaches the other device of the
 * same account, carrying the merged document.
 *
 * The merge itself is proved in `SharedSyncServerMergeTest`; what is checked
 * here is that the fixture is wired the way the interface says it is — one
 * account's devices share a server, and the answer to a push is a real answer.
 */
@Tag("fast")
class SharedSyncServerSelfCheckTest {
    @Test
    fun `push on one client is visible to another client pull`() =
        runTest {
            val server = SharedSyncServer()
            val a = server.client("account-a")
            val b = server.client("account-a")

            val response =
                a.batchPush(
                    BatchPushRequest(
                        deviceId = "dev-a",
                        profileId = "prof-1",
                        patches = listOf(titlePatch("p1", "Buy milk")),
                    ),
                )
            assertTrue(response.results.single().ok)

            val events = b.getEventsSince(0L)
            assertEquals(1, events.size)
            assertEquals("t1", events.single().entityId)
            assertEquals(JsonPrimitive("Buy milk"), events.single().document()["title"])
        }

    /**
     * The account is the transport's identity, and it decides what a pull answers.
     *
     * A client is created for one account and cannot ask for another account's
     * events: the server keys its feed by the account the push was made under,
     * and answers a pull with that account's events only.
     */
    @Test
    fun `a push is invisible to a client of another account`() =
        runTest {
            val server = SharedSyncServer()
            val a = server.client("account-a")
            val anotherDeviceOfA = server.client("account-a")
            val b = server.client("account-b")

            val response =
                a.batchPush(
                    BatchPushRequest(
                        deviceId = "dev-a",
                        profileId = "prof-1",
                        patches = listOf(titlePatch("p1", "Buy milk")),
                    ),
                )
            assertTrue(response.results.single().ok)

            assertEquals(1, anotherDeviceOfA.getEventsSince(0L).size)
            assertTrue(b.getEventsSince(0L).isEmpty())
        }

    /**
     * The accounts' events interleave, and each account keeps its own place in the feed.
     *
     * The server's LSN is global: every event takes the next number, whoever
     * pushed it. That is what makes a position a position — a device that has
     * seen LSN 3 has seen everything up to 3, including the events of other
     * accounts, which it simply does not see.
     *
     * So a pull that resumes from a position must not miss the account's own
     * event that came after another account's, and it must not hand the other
     * account's event over either.
     */
    @Test
    fun `the events of two accounts interleave without mixing their feeds`() =
        runTest {
            val server = SharedSyncServer()
            val a = server.client("account-a")
            val b = server.client("account-b")

            a.batchPush(patchOf("p-a1", "t1", "One", 1_000L))
            b.batchPush(patchOf("p-b1", "t2", "Two", 2_000L))
            a.batchPush(patchOf("p-a2", "t3", "Three", 3_000L))

            val eventsOfA = a.getEventsSince(0L)
            val eventsOfB = b.getEventsSince(0L)

            assertEquals(
                listOf("t1", "t3"),
                eventsOfA.map { it.entityId },
                "the account sees its own events and nobody else's",
            )
            assertEquals(
                listOf("t2"),
                eventsOfB.map { it.entityId },
                "the other account sees its own event and nobody else's",
            )
            assertEquals(
                listOf(1L, 2L, 3L),
                listOf(eventsOfA.first().serverLsn, eventsOfB.single().serverLsn, eventsOfA.last().serverLsn),
                "the LSN is global: the events take the numbers in the order they arrived",
            )
            assertEquals(
                listOf("t3"),
                a.getEventsSince(1L).map { it.entityId },
                "a pull that resumes from a position gets the account's own next event, and not the other account's",
            )
        }

    private fun patchOf(
        patchId: String,
        entityId: String,
        title: String,
        clockMillis: Long,
    ): BatchPushRequest =
        BatchPushRequest(
            deviceId = "dev-a",
            profileId = "prof-1",
            patches =
                listOf(
                    DeltaPatch(
                        patchId = patchId,
                        entityId = entityId,
                        entityType = DocType.Task,
                        baseVersion = 0L,
                        ops = listOf(FieldChange("title", FieldOp.SET, JsonPrimitive(title))),
                        hlc = Hlc.of(clockMillis, 0, "dev-a"),
                    ),
                ),
        )

    private fun titlePatch(
        patchId: String,
        title: String,
    ): DeltaPatch =
        DeltaPatch(
            patchId = patchId,
            entityId = "t1",
            entityType = DocType.Task,
            baseVersion = 0L,
            ops = listOf(FieldChange("title", FieldOp.SET, JsonPrimitive(title))),
            hlc = Hlc.of(1_000L, 0, "dev-a"),
        )
}

private fun SyncEvent.document(): JsonObject = data as JsonObject
