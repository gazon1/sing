package com.singularity.todo.core.sync.binary

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.sync.BatchPushRequest
import com.singularity.todo.core.sync.DeltaPatch
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.FieldChange
import com.singularity.todo.core.sync.FieldOp
import com.singularity.todo.core.sync.Hlc
import com.singularity.todo.core.sync.SupabaseSyncApiClient
import com.singularity.todo.core.sync.SyncRpc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import com.singularity.todo.sync.proto.v1.BatchRejection as ProtoBatchRejection
import com.singularity.todo.sync.proto.v1.PushResponse as ProtoPushResponse

/**
 * The Protobuf client, on its own.
 *
 * ## What is checked here that the contract test does not
 *
 * The contract test drives both transports against the same backend and
 * compares their answers. What it cannot show is that a REFUSAL means the
 * same thing on both wires - because a refusal is an error, and an error is
 * not an answer that can be compared for equality.
 *
 * So the refusal is checked here: the Protobuf client throws the very error
 * the JSON client throws, with the same code. The dashboard groups by the
 * code, and a refusal that arrived under two different codes would split one
 * group into two.
 */
@Tag("fast")
class ProtobufSyncApiClientTest {
    @Test
    fun `a refusal becomes the same error the JSON client throws`() =
        runTest {
            val jsonError =
                assertFailsWith<AppError> {
                    SupabaseSyncApiClient(RefusingRpc()).batchPush(request())
                }
            val protobufError =
                assertFailsWith<AppError> {
                    ProtobufSyncApiClient(RefusingTransport()).batchPush(request())
                }

            assertIs<AppError.Rejected>(jsonError)
            assertIs<AppError.Rejected>(protobufError)
            assertEquals(jsonError.code, protobufError.code)
        }

    @Test
    fun `an answer the server refused is not an empty answer`() =
        runTest {
            val error =
                assertFailsWith<AppError> {
                    ProtobufSyncApiClient(RefusingTransport()).batchPush(request())
                }

            // A refusal carries no results, and an answer with no results is the
            // answer to an empty batch. The two must not be confused.
            assertTrue(error.message!!.contains("protocol"))
        }

    @Test
    fun `a server that is not there fails the push`() =
        runTest {
            val error =
                assertFailsWith<AppError> {
                    ProtobufSyncApiClient(UnreachableTransport()).batchPush(request())
                }

            assertIs<AppError.Network>(error)
        }

    @Test
    fun `the metrics count the transport, and nothing else`() =
        runTest {
            val metrics = SyncTransportMetrics()
            val client = ProtobufSyncApiClient(AnsweringTransport(), metrics)

            client.batchPush(request())

            assertEquals(1L, metrics.count("protobuf", "push", "ok"))
            assertEquals(0L, metrics.count("protobuf", "push", "failed"))
        }

    @Test
    fun `a failed request is not sent again`() =
        runTest {
            val transport = UnreachableTransport()

            assertFailsWith<AppError> {
                ProtobufSyncApiClient(transport).batchPush(request())
            }

            // The engine's next cycle finds the queued row and asks again. A
            // retry HERE would send the same patch twice without the engine
            // knowing, and the answer would be the server's - not the client's
            // decision to make.
            assertEquals(1, transport.calls, "the transport must not retry by itself")
        }

    @Test
    fun `a cancelled request is not a network error`() =
        runTest {
            // A coroutine that is cancelled mid-request is not a failed
            // request: reporting it as one puts a spurious failure into the
            // crash reporter every time a sync is superseded.
            val failure =
                assertFailsWith<CancellationException> {
                    ProtobufSyncApiClient(CancellingTransport()).batchPush(request())
                }

            assertEquals("the caller left", failure.message)
        }

    @Test
    fun `the server's own words do not reach the caller`() =
        runTest {
            val error =
                assertFailsWith<AppError> {
                    ProtobufSyncApiClient(RefusingStatusTransport()).batchPush(request())
                }

            // The ingress answers a refusal with a code and nothing else, and
            // the client turns that answer into a failure of its own: the
            // status, and a domain code it may group by. What the ingress
            // said in words never reaches the caller - and the error carries
            // no document type, no field name, no patch id.
            assertIs<AppError.Network>(error)
            assertTrue(
                error.code.startsWith("sync."),
                "the failure is a domain code, not the ingress's own text: ${error.code}",
            )
            assertTrue(
                error.message!!.contains("400"),
                "the failure names the status the ingress answered with",
            )
            assertFalse(
                error.message!!.contains("title") ||
                    error.message!!.contains("unknown_document_type"),
                "the failure must not carry the ingress's answer back: ${error.message}",
            )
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
                        baseVersion = 1,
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
     * The JSON transport's answer to a refused batch.
     */
    private class RefusingRpc : SyncRpc {
        override suspend fun call(
            function: String,
            params: JsonObject,
        ): String =
            """
            {"rejected":true,"error":"unsupported_protocol_version","protocolVersion":1,
            "minProtocolVersion":2,"maxProtocolVersion":3,"updateRequired":true}
            """.trimIndent()
    }

    /**
     * The Protobuf transport's answer to a refused batch.
     */
    private class RefusingTransport : SyncBinaryTransport {
        override suspend fun post(
            path: String,
            body: ByteArray,
        ): SyncBinaryResponse {
            val answer =
                ProtoPushResponse.ADAPTER.encode(
                    ProtoPushResponse(
                        rejection =
                            ProtoBatchRejection(
                                error = "unsupported_protocol_version",
                                protocol_version = 1,
                                min_protocol_version = 2,
                                max_protocol_version = 3,
                                update_required = true,
                            ),
                    ),
                )
            return SyncBinaryResponse(status = 200, body = answer)
        }
    }

    /**
     * A transport that answers a batch as the server would.
     */
    private class AnsweringTransport : SyncBinaryTransport {
        override suspend fun post(
            path: String,
            body: ByteArray,
        ): SyncBinaryResponse {
            val answer =
                ProtoPushResponse.ADAPTER.encode(
                    ProtoPushResponse(
                        results =
                            listOf(
                                com.singularity.todo.sync.proto.v1.PatchResult(
                                    patch_id = "patch-1",
                                    ok = true,
                                ),
                            ),
                    ),
                )
            return SyncBinaryResponse(status = 200, body = answer)
        }
    }

    /**
     * A transport that cannot reach the server.
     *
     * It counts the requests it was given, so a test can see that a failure
     * did not become a second, hidden request.
     */
    private class UnreachableTransport : SyncBinaryTransport {
        var calls = 0

        override suspend fun post(
            path: String,
            body: ByteArray,
        ): SyncBinaryResponse {
            calls += 1
            error("The host is unreachable.")
        }
    }

    /**
     * A transport whose request was cancelled.
     */
    private class CancellingTransport : SyncBinaryTransport {
        override suspend fun post(
            path: String,
            body: ByteArray,
        ): SyncBinaryResponse = throw CancellationException("the caller left")
    }

    /**
     * A transport whose answer is a refusal with a status of its own.
     *
     * The body is what an ingress that answered with sentences would send:
     * a code, and then the words of the failure behind it. The client must
     * not pass any of it on.
     */
    private class RefusingStatusTransport : SyncBinaryTransport {
        override suspend fun post(
            path: String,
            body: ByteArray,
        ): SyncBinaryResponse =
            SyncBinaryResponse(
                status = 400,
                body =
                    "sync.unknown_document_type: the patch names the field 'title'".encodeToByteArray(),
            )
    }
}
