package com.singularity.todo.core.sync

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.sync.binary.RoutingSyncApiClient
import com.singularity.todo.test.fakes.RecordingSyncApiClient
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Which wire the application's sync client speaks on.
 *
 * The two facts under test: a project that HAS a binary ingress syncs over
 * Protobuf, and a project that has none syncs over JSON - and the second is
 * the rollback, because clearing the ingress address is what takes a project
 * back to the JSON wire.
 */
@Tag("fast")
class SyncTransportSelectionTest {
    @Test
    fun `a project with an ingress syncs over the binary wire`() =
        runTest {
            val json = RecordingSyncApiClient()
            val protobuf = RecordingSyncApiClient()
            val client = RoutingSyncApiClient(json, protobuf, ingressConfigured = { true })

            client.batchPush(request())

            assertEquals(1, protobuf.pushCalls.size)
            assertEquals(0, json.pushCalls.size)
        }

    @Test
    fun `a project without an ingress syncs over the JSON wire`() =
        runTest {
            val json = RecordingSyncApiClient()
            val protobuf = RecordingSyncApiClient()
            val client = RoutingSyncApiClient(json, protobuf, ingressConfigured = { false })

            client.batchPush(request())

            assertEquals(1, json.pushCalls.size)
            assertEquals(0, protobuf.pushCalls.size)
        }

    @Test
    fun `clearing the ingress address is the rollback`() =
        runTest {
            val json = RecordingSyncApiClient()
            val protobuf = RecordingSyncApiClient()
            // The ingress address lives in the project's configuration, and the
            // configuration can change while the app is running: the decision
            // is made per request, not once per process.
            var hasIngress = true
            val client = RoutingSyncApiClient(json, protobuf, ingressConfigured = { hasIngress })

            client.batchPush(request())
            hasIngress = false
            client.batchPush(request())

            assertEquals(1, protobuf.pushCalls.size)
            assertEquals(1, json.pushCalls.size)
        }

    @Test
    fun `the pull and the snapshot travel on the same wire as the push`() =
        runTest {
            val json = RecordingSyncApiClient()
            val protobuf = RecordingSyncApiClient()
            val client = RoutingSyncApiClient(json, protobuf, ingressConfigured = { true })

            client.getEventsSince(sinceLsn = 0L)
            client.getProfileSnapshot()

            assertEquals(1, protobuf.pullCalls.size)
            assertEquals(0, json.pullCalls.size)
        }

    @Test
    fun `the in-flight callback reaches both wires`() =
        runTest {
            val json = RecordingSyncApiClient()
            val protobuf = RecordingSyncApiClient()
            val client = RoutingSyncApiClient(json, protobuf, ingressConfigured = { true })
            var fired = 0

            client.onBeforeResponseLoop = { _, _ -> fired++ }
            client.batchPush(request())

            assertTrue(json.onBeforeResponseLoop === client.onBeforeResponseLoop)
            assertTrue(protobuf.onBeforeResponseLoop === client.onBeforeResponseLoop)
            assertEquals(0, fired)
        }

    @Test
    fun `a failing binary wire does not fall back to the JSON wire`() =
        runTest {
            val json = RecordingSyncApiClient()
            val protobuf = FailingSyncApiClient()
            val client = RoutingSyncApiClient(json, protobuf, ingressConfigured = { true })

            // The failure is the caller's to see: a silent downgrade would hide
            // a broken ingress behind a wire that happens to work, and the next
            // push would go out twice without the engine knowing.
            assertFailsWith<AppError.Network> { client.batchPush(request()) }

            assertEquals(1, protobuf.pushCalls.size, "the binary wire was asked once")
            assertEquals(0, json.pushCalls.size, "the JSON wire must not take over on its own")
        }

    private fun request(): BatchPushRequest =
        BatchPushRequest(
            deviceId = "device-1",
            profileId = "profile-1",
            patches =
                listOf(
                    DeltaPatch(
                        patchId = "patch-1",
                        entityId = "task-1",
                        entityType = DocType.Task,
                        baseVersion = 1L,
                    ),
                ),
        )

    /**
     * A wire that cannot reach the server.
     *
     * It records the calls it was asked for, so a test can see that it was
     * asked ONCE and that nothing else was asked in its place.
     */
    private class FailingSyncApiClient : SyncApiClient {
        val pushCalls = mutableListOf<BatchPushRequest>()

        override suspend fun batchPush(request: BatchPushRequest): BatchPushResponse {
            pushCalls += request
            throw AppError.Network("The sync ingress is not there.", code = "sync.rpc_failed")
        }

        override suspend fun getEventsSince(
            sinceLsn: Long,
            limit: Int,
        ): List<SyncEvent> = emptyList()

        override suspend fun testConnection(): Result<Unit> = Result.failure(AppError.Network("no"))

        override suspend fun getRemoteConfig(): JsonObject? = null

        override var onBeforeResponseLoop: (
            pending: MutableList<SyncOutboxEntity>,
            response: BatchPushResponse,
        ) -> Unit = { _, _ -> }
    }
}
