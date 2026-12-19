package com.singularity.todo.sync.ingress

import com.singularity.todo.core.sync.BatchPushRequest
import com.singularity.todo.core.sync.DeltaPatch
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.FieldChange
import com.singularity.todo.core.sync.FieldOp
import com.singularity.todo.core.sync.Hlc
import com.singularity.todo.core.sync.SupabaseSyncApiClient
import com.singularity.todo.core.sync.SyncContract
import com.singularity.todo.core.sync.SyncRpc
import com.singularity.todo.core.sync.binary.ProtobufSyncApiClient
import com.singularity.todo.core.sync.binary.SyncBinaryPaths
import com.singularity.todo.core.sync.binary.SyncBinaryResponse
import com.singularity.todo.core.sync.binary.SyncBinaryTransport
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The contract test: the SAME scenario through both transports.
 *
 * ## What is being claimed
 *
 * That the Protobuf transport is a second WIRE and not a second
 * IMPLEMENTATION. The claim has two halves, and both are checked here:
 *
 *   1. the two clients answer the same thing - the same patch results, the
 *      same events, the same cursor, the same snapshot;
 *   2. the server was asked the same thing - the arguments that reached the
 *      database are byte for byte the same on both wires.
 *
 * The second half is the one that matters. The first could hold by accident
 * if the two transports happened to agree on a simple answer; the second
 * cannot, unless the arguments are literally the same bytes - and the
 * arguments are what the merge, the idempotency cache and the row-level
 * policies read.
 *
 * ## How the Protobuf side is driven
 *
 * Through the ingress codec, with the same backend the JSON client talks to.
 * So the Protobuf side is not a mock of the ingress: it is the ingress,
 * decoding the contract's bytes and calling the database the way the
 * production service does.
 */
@Tag("fast")
class SyncTransportContractTest {
    private val backend = ScriptedBackend()

    private val json = SupabaseSyncApiClient(backend)

    private val protobuf =
        ProtobufSyncApiClient(IngressTransport(SyncIngressCodec(backend)))

    @Test
    fun `a batch push answers the same on both wires`() =
        runTest {
            val request = batchRequest()

            val jsonAnswer = json.batchPush(request)
            val protobufAnswer = protobuf.batchPush(request)

            assertEquals(jsonAnswer, protobufAnswer)
            assertEquals(1, jsonAnswer.results.size)
            assertTrue(jsonAnswer.results.single().ok)
        }

    @Test
    fun `a batch push asks the database the same on both wires`() =
        runTest {
            val request = batchRequest()

            json.batchPush(request)
            protobuf.batchPush(request)

            val calls = backend.calls
            assertEquals(2, calls.size)
            assertEquals(calls[0].function, calls[1].function)
            assertEquals("sync_batch_apply", calls[0].function)
            // The arguments, byte for byte. Not "the same fields" - the same
            // JSON, because the server reads the JSON.
            assertEquals(calls[0].params.toString(), calls[1].params.toString())
        }

    @Test
    fun `a pull page answers the same on both wires`() =
        runTest {
            val jsonPage = json.getEventsSincePage(40, 50)
            val protobufPage = protobuf.getEventsSincePage(40, 50)

            assertEquals(jsonPage, protobufPage)
            assertEquals(1, jsonPage.events.size)
            assertEquals(42L, jsonPage.nextLsn)
        }

    @Test
    fun `a pull page asks the database the same on both wires`() =
        runTest {
            json.getEventsSincePage(40, 50)
            protobuf.getEventsSincePage(40, 50)

            val calls = backend.calls
            assertEquals(2, calls.size)
            assertEquals(calls[0].params.toString(), calls[1].params.toString())
        }

    @Test
    fun `the profile snapshot answers the same on both wires`() =
        runTest {
            assertEquals(json.getProfileSnapshot(), protobuf.getProfileSnapshot())
            assertEquals(1, json.getProfileSnapshot().documents.size)
            // The boundary is what tells a superseded event from a live one, so a
            // wire that drops it is a wire that can put an old document back on
            // top of a new one.
            assertEquals(42L, protobuf.getProfileSnapshot().boundaryLsn)
        }

    @Test
    fun `the health check answers the same on both wires`() =
        runTest {
            assertTrue(json.testConnection().isSuccess)
            assertTrue(protobuf.testConnection().isSuccess)
        }

    @Test
    fun `the Protobuf wire carries the caller's own credentials`() =
        runTest {
            protobuf.batchPush(batchRequest())

            val call = backend.calls.single()
            assertEquals(AUTHORIZATION, call.authorization)
        }

    private fun batchRequest(): BatchPushRequest =
        BatchPushRequest(
            protocolVersion = SyncContract.CURRENT_PROTOCOL_VERSION,
            deviceId = "device-1",
            profileId = "profile-1",
            patches =
                listOf(
                    DeltaPatch(
                        patchId = "patch-1",
                        entityId = "task-1",
                        entityType = DocType.Task,
                        baseVersion = 3,
                        hlc = Hlc("1700000000000:0:device-1"),
                        ops =
                            listOf(
                                FieldChange(
                                    field = "title",
                                    op = FieldOp.SET,
                                    value = JsonPrimitive("Buy milk"),
                                ),
                            ),
                    ),
                ),
        )

    /**
     * The database, and the record of what it was asked.
     */
    private class ScriptedBackend :
        SyncRpc,
        AuthenticatedSyncRpc {
        data class Call(val function: String, val params: JsonObject, val authorization: String?)

        val calls = mutableListOf<Call>()

        override suspend fun call(
            function: String,
            params: JsonObject,
        ): String {
            calls += Call(function, params, null)
            return answer(function)
        }

        override suspend fun call(
            function: String,
            params: JsonObject,
            authorization: String,
        ): String {
            calls += Call(function, params, authorization)
            return answer(function)
        }

        private fun answer(function: String): String =
            when (function) {
                "sync_batch_apply" -> {
                    """
                    {"results":[{"patchId":"patch-1","ok":true,"cached":false,
                    "conflict":false,"newVersion":7}]}
                    """.trimIndent()
                }

                "sync_events_since" -> {
                    """
                    {"events":[{"serverLsn":41,"entityId":"task-1","entityType":"task",
                    "eventType":"updated","data":{"title":"Buy milk"},
                    "serverTs":1700000000000,"protocolVersion":1,"profileId":""}],
                    "nextLsn":42,"hasMore":false}
                    """.trimIndent()
                }

                "sync_profile_snapshot" -> {
                    """
                    {"profiles":[{"id":"profile-1","name":"Home"}],"boundaryLsn":42}
                    """.trimIndent()
                }

                "sync_health" -> {
                    """
                    {"ok":true,"ownerId":"11111111-1111-1111-1111-111111111111",
                    "serverTs":1700000000000}
                    """.trimIndent()
                }

                else -> {
                    error("The backend has no answer for " + function)
                }
            }
    }

    /**
     * The Protobuf wire, driven through the ingress codec.
     *
     * The same codec the production service runs, with the same backend the
     * JSON client talks to. So a difference between the two answers is a
     * difference between the transports and not between the doubles.
     */
    private class IngressTransport(private val codec: SyncIngressCodec) : SyncBinaryTransport {
        override suspend fun post(
            path: String,
            body: ByteArray,
        ): SyncBinaryResponse {
            val answer =
                when (path) {
                    SyncBinaryPaths.PUSH -> codec.push(body, AUTHORIZATION)
                    SyncBinaryPaths.PULL -> codec.pull(body, AUTHORIZATION)
                    SyncBinaryPaths.SNAPSHOT -> codec.snapshot(body, AUTHORIZATION)
                    SyncBinaryPaths.HEALTH -> codec.health(body, AUTHORIZATION)
                    else -> error("There is no route for " + path)
                }
            return SyncBinaryResponse(status = 200, body = answer)
        }
    }

    private companion object {
        const val AUTHORIZATION = "Bearer the-callers-own-token"
    }
}
