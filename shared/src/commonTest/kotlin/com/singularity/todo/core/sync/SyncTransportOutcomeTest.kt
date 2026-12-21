package com.singularity.todo.core.sync

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.TransportException
import com.singularity.todo.core.error.TransportFailure
import com.singularity.todo.core.sync.binary.ProtobufSyncApiClient
import com.singularity.todo.core.sync.binary.SyncBinaryResponse
import com.singularity.todo.core.sync.binary.SyncBinaryTransport
import com.singularity.todo.core.sync.binary.SyncTransportMetrics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import com.singularity.todo.sync.proto.v1.BatchRejection as ProtoBatchRejection
import com.singularity.todo.sync.proto.v1.HealthResponse as ProtoHealthResponse
import com.singularity.todo.sync.proto.v1.PushResponse as ProtoPushResponse

/**
 * What the two transports count, and what they count it as.
 *
 * ## What is at stake
 *
 * The counters are the evidence the rollout is measured by: #3764 reads them
 * to decide how much of the traffic is binary and how often the binary wire
 * fails. A counter that says `ok` for a push the server refused is not a
 * counter - it is a number that says the opposite of what happened.
 *
 * So the rules are:
 *
 *  - one logical operation counts exactly ONE outcome;
 *  - a 2xx answer is not a success - the answer has to be read and read as a
 *    success;
 *  - the two wires use the SAME names for the SAME situations, so that the
 *    rollout reads one table and not two.
 *  - an outcome names the CATEGORY and, when the exchange got one, the HTTP
 *    STATUS: a 401 is a `failed` that says `401`, and a call that never
 *    arrived is a `failed` that names no status. The two wires answer with
 *    the same category AND the same status, or the rollout compares two
 *    vocabularies again.
 *
 * ## Why both wires are in one test
 *
 * A rule that is checked on one wire only is a rule the other wire can break
 * without anybody noticing. The situations below are driven through BOTH
 * clients, and the outcome names are compared - a refused batch is
 * `rejected` on the JSON wire and on the binary one, and an answer that
 * cannot be read is `malformed` on both.
 * The status is compared too: it is read out of the counted outcome, the way
 * a dashboard would read it, so that a test cannot pass on the category
 * alone while the status quietly went missing.
 */
@Tag("fast")
class SyncTransportOutcomeTest {
    @Test
    fun `a refused batch is a refusal on both wires`() =
        runTest {
            val json = SyncTransportMetrics()
            val protobuf = SyncTransportMetrics()

            assertFailsWith<AppError> {
                SupabaseSyncApiClient(RefusingRpc(), json).batchPush(request())
            }
            assertFailsWith<AppError> {
                ProtobufSyncApiClient(RefusingTransport(), protobuf).batchPush(request())
            }

            assertEquals(1L, json.count("json", "push", "rejected"))
            assertEquals(1L, protobuf.count("protobuf", "push", "rejected"))
            // The server answered `200`. That is not a successful push, and
            // the counters must not say it is.
            assertEquals(0L, json.count("json", "push", "ok"))
            assertEquals(0L, protobuf.count("protobuf", "push", "ok"))
        }

    @Test
    fun `an answer that cannot be read is malformed on both wires`() =
        runTest {
            val json = SyncTransportMetrics()
            val protobuf = SyncTransportMetrics()

            assertFailsWith<AppError> {
                SupabaseSyncApiClient(UnreadableRpc(), json).batchPush(request())
            }
            assertFailsWith<AppError> {
                ProtobufSyncApiClient(UnreadableTransport(), protobuf).batchPush(request())
            }

            assertEquals(1L, json.count("json", "push", "malformed_http_200"))
            assertEquals(1L, protobuf.count("protobuf", "push", "malformed_http_200"))
            assertEquals(0L, json.count("json", "push", "ok"))
            assertEquals(0L, protobuf.count("protobuf", "push", "ok"))
        }

    @Test
    fun `a call that never arrived is a failure, not a malformed answer`() =
        runTest {
            val protobuf = SyncTransportMetrics()

            assertFailsWith<AppError> {
                ProtobufSyncApiClient(UnreachableTransport(), protobuf).batchPush(request())
            }

            assertEquals(1L, protobuf.count("protobuf", "push", "failed"))
            assertEquals(0L, protobuf.count("protobuf", "push", "malformed"))
            assertEquals(0L, protobuf.count("protobuf", "push", "ok"))
        }

    @Test
    fun `an answer with a status keeps the status in the outcome`() =
        runTest {
            val protobuf = SyncTransportMetrics()

            assertFailsWith<AppError> {
                ProtobufSyncApiClient(StatusTransport(503), protobuf).batchPush(request())
            }

            // `503` and `401` are different things, and a rollout that
            // cannot tell them apart cannot say what is wrong.
            assertEquals(1L, protobuf.count("protobuf", "push", "failed_http_503"))
            assertEquals(0L, protobuf.count("protobuf", "push", "failed"))
            assertEquals(0L, protobuf.count("protobuf", "push", "ok"))
        }

    @Test
    fun `a server that says it is not healthy is not a healthy check`() =
        runTest {
            val protobuf = SyncTransportMetrics()

            val result =
                ProtobufSyncApiClient(HealthTransport(ok = false), protobuf).testConnection()

            assertTrue(result.isFailure, "an unhealthy server is not a successful health check")
            assertEquals(1L, protobuf.count("protobuf", "health", "rejected"))
            assertEquals(0L, protobuf.count("protobuf", "health", "ok"))
        }

    @Test
    fun `a health check that works is a success on both wires`() =
        runTest {
            val json = SyncTransportMetrics()
            val protobuf = SyncTransportMetrics()

            assertTrue(SupabaseSyncApiClient(AnsweringRpc(), json).testConnection().isSuccess)
            assertTrue(ProtobufSyncApiClient(HealthTransport(ok = true), protobuf).testConnection().isSuccess)

            assertEquals(1L, json.count("json", "health", "ok"))
            assertEquals(1L, protobuf.count("protobuf", "health", "ok"))
        }

    @Test
    fun `one operation counts one outcome`() =
        runTest {
            val protobuf = SyncTransportMetrics()

            ProtobufSyncApiClient(AnsweringTransport(), protobuf).batchPush(request())

            val counters = protobuf.snapshot()
            assertEquals(1, counters.size, "one operation must not be counted twice: $counters")
            assertEquals(1L, counters.values.sum())
        }

    @Test
    fun `a cancelled call counts nothing`() =
        runTest {
            val protobuf = SyncTransportMetrics()

            assertFailsWith<CancellationException> {
                ProtobufSyncApiClient(CancellingTransport(), protobuf).batchPush(request())
            }

            // A coroutine that was cancelled is not a failed request, and a
            // failed request it never was.
            assertEquals(emptyMap<String, Long>(), protobuf.snapshot())
        }

    @Test
    fun `a successful JSON pull is counted`() =
        runTest {
            val json = SyncTransportMetrics()

            SupabaseSyncApiClient(EventsPageRpc(), json).getEventsSincePage(
                sinceLsn = 0L,
                limit = 10,
                capabilities = setOf(DocType.Task),
            )

            assertEquals(1L, json.count("json", "pull", "ok"))
        }

    @Test
    fun `an unreadable JSON pull is malformed and not ok`() =
        runTest {
            val json = SyncTransportMetrics()

            assertFailsWith<AppError> {
                SupabaseSyncApiClient(UnreadableEventsRpc(), json).getEventsSincePage(
                    sinceLsn = 0L,
                    limit = 10,
                    capabilities = setOf(DocType.Task),
                )
            }

            assertEquals(1L, json.count("json", "pull", "malformed_http_200"))
            assertEquals(0L, json.count("json", "pull", "ok"))
        }

    @Test
    fun `a JSON pull that never arrived is a failure`() =
        runTest {
            val json = SyncTransportMetrics()

            assertFailsWith<AppError> {
                SupabaseSyncApiClient(UnreachableRpc(), json).getEventsSincePage(
                    sinceLsn = 0L,
                    limit = 10,
                    capabilities = setOf(DocType.Task),
                )
            }

            assertEquals(1L, json.count("json", "pull", "failed"))
            assertEquals(0L, json.count("json", "pull", "ok"))
        }

    @Test
    fun `a JSON pull counts one outcome and only one`() =
        runTest {
            val json = SyncTransportMetrics()

            SupabaseSyncApiClient(EventsPageRpc(), json).getEventsSincePage(
                sinceLsn = 0L,
                limit = 10,
                capabilities = setOf(DocType.Task),
            )

            val counters = json.snapshot()
            assertEquals(1, counters.size, "one pull must not be counted twice: $counters")
            assertEquals(1L, counters.values.sum())
        }

    @Test
    fun `a cancelled JSON pull counts nothing`() =
        runTest {
            val json = SyncTransportMetrics()

            assertFailsWith<CancellationException> {
                SupabaseSyncApiClient(CancellingRpc(), json).getEventsSincePage(
                    sinceLsn = 0L,
                    limit = 10,
                    capabilities = setOf(DocType.Task),
                )
            }

            // A coroutine that was cancelled is not a failed request, and a
            // failed request it never was.
            assertEquals(emptyMap<String, Long>(), json.snapshot())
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
                                    value = kotlinx.serialization.json.JsonPrimitive("Buy milk"),
                                ),
                            ),
                    ),
                ),
        )

    @Test
    fun `both wires count a refusal with a status the same way`() =
        runTest {
            for (status in listOf(401, 429, 500)) {
                val json = SyncTransportMetrics()
                val protobuf = SyncTransportMetrics()

                assertFailsWith<AppError> {
                    SupabaseSyncApiClient(StatusRpc(status), json).batchPush(request())
                }
                assertFailsWith<AppError> {
                    ProtobufSyncApiClient(StatusTransport(status), protobuf).batchPush(request())
                }

                // A 401, a 429 and a 503 are three different things, and the
                // two wires have to say the same thing about each of them.
                assertEquals("failed" to status, outcomeOf(json))
                assertEquals(outcomeOf(json), outcomeOf(protobuf))
                assertEquals(0L, json.count("json", "push", "ok"))
                assertEquals(0L, protobuf.count("protobuf", "push", "ok"))
            }
        }

    @Test
    fun `both wires count an answer they cannot read the same way`() =
        runTest {
            val json = SyncTransportMetrics()
            val protobuf = SyncTransportMetrics()

            assertFailsWith<AppError> {
                SupabaseSyncApiClient(UnreadableRpc(), json).batchPush(request())
            }
            assertFailsWith<AppError> {
                ProtobufSyncApiClient(UnreadableTransport(), protobuf).batchPush(request())
            }

            // The answer arrived and could not be read: the status says so,
            // and it is the same status on both wires.
            assertEquals("malformed" to 200, outcomeOf(json))
            assertEquals(outcomeOf(json), outcomeOf(protobuf))
        }

    @Test
    fun `both wires count a call that never arrived the same way`() =
        runTest {
            val json = SyncTransportMetrics()
            val protobuf = SyncTransportMetrics()

            assertFailsWith<AppError> {
                SupabaseSyncApiClient(UnreachableRpc(), json).batchPush(request())
            }
            assertFailsWith<AppError> {
                ProtobufSyncApiClient(UnreachableTransport(), protobuf).batchPush(request())
            }

            // No answer, so no status: a failure that names a status is a
            // failure the server answered, and this one was not.
            assertEquals("failed" to null, outcomeOf(json))
            assertEquals(outcomeOf(json), outcomeOf(protobuf))
        }

    @Test
    fun `both wires count a successful answer the same way`() =
        runTest {
            val json = SyncTransportMetrics()
            val protobuf = SyncTransportMetrics()

            SupabaseSyncApiClient(AppliedRpc(), json).batchPush(request())
            ProtobufSyncApiClient(AnsweringTransport(), protobuf).batchPush(request())

            assertEquals("ok" to null, outcomeOf(json))
            assertEquals(outcomeOf(json), outcomeOf(protobuf))
        }

    @Test
    fun `both wires count a cancelled call the same way`() =
        runTest {
            val json = SyncTransportMetrics()
            val protobuf = SyncTransportMetrics()

            assertFailsWith<CancellationException> {
                SupabaseSyncApiClient(CancellingRpc(), json).batchPush(request())
            }
            assertFailsWith<CancellationException> {
                ProtobufSyncApiClient(CancellingTransport(), protobuf).batchPush(request())
            }

            // A cancelled coroutine is not a failed request, on either wire.
            assertEquals(emptyMap<String, Long>(), json.snapshot())
            assertEquals(emptyMap<String, Long>(), protobuf.snapshot())
        }

    @Test
    fun `both wires count a timeout the same way`() =
        runTest {
            val json = SyncTransportMetrics()
            val protobuf = SyncTransportMetrics()

            assertFailsWith<AppError> {
                SupabaseSyncApiClient(TimeoutRpc(), json).batchPush(request())
            }
            assertFailsWith<AppError> {
                ProtobufSyncApiClient(TimeoutTransport(), protobuf).batchPush(request())
            }

            // A timeout is a failure of the exchange, and the exchange got no
            // answer - so there is no status to name. It is NOT a
            // cancellation: the caller is still there, waiting for an answer
            // that is not coming.
            assertEquals("failed" to null, outcomeOf(json))
            assertEquals(outcomeOf(json), outcomeOf(protobuf))
        }

    @Test
    fun `a refused status keeps the public failure the same`() =
        runTest {
            val json = SyncTransportMetrics()

            val error =
                assertFailsWith<AppError.Unauthorized> {
                    SupabaseSyncApiClient(StatusRpc(401), json).batchPush(request())
                }

            // The status is instrumentation: the failure the caller sees is
            // the one it has always seen.
            assertEquals("sync.unauthorized", error.code)
            assertEquals(1L, json.count("json", "push", "failed_http_401"))
        }

    /**
     * The outcome one operation counted, as a category and a status.
     *
     * The counters are the contract, and the contract is not only the name:
     * it is the name AND the status inside it. A reader that cannot take the
     * two apart cannot tell a refusal from a lost connection, so the test
     * takes them apart the same way a dashboard would.
     */
    private suspend fun outcomeOf(metrics: SyncTransportMetrics): Pair<String, Int?> {
        val outcomes = metrics.snapshot().keys.map { it.substringAfterLast('/') }
        assertEquals(1, outcomes.size, "one operation must count exactly one outcome: $outcomes")
        val outcome = outcomes.single()
        return SyncTransportMetrics.categoryOf(outcome) to SyncTransportMetrics.statusOf(outcome)
    }

    /** The JSON transport's answer to a refused batch. */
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

    /** The JSON transport's answer that cannot be read as a batch answer. */
    private class UnreadableRpc : SyncRpc {
        override suspend fun call(
            function: String,
            params: JsonObject,
        ): String = """{"results":"not-a-list-of-results"}"""
    }

    /** The JSON transport's answer to a batch, as the server would send it. */
    private class AppliedRpc : SyncRpc {
        override suspend fun call(
            function: String,
            params: JsonObject,
        ): String = """{"results":[{"patchId":"patch-1","ok":true}]}"""
    }

    /**
     * The JSON transport's refusal, with the status the server answered with.
     *
     * The status is carried the way the seam carries it - beside the failure
     * - because the failure the caller sees does not carry it.
     */
    private class StatusRpc(private val status: Int) : SyncRpc {
        override suspend fun call(
            function: String,
            params: JsonObject,
        ): String =
            throw SyncHttpFailure(
                status = status,
                error =
                    TransportException(
                        failure =
                            if (status == 401) {
                                TransportFailure.UNAUTHORIZED
                            } else {
                                TransportFailure.REJECTED
                            },
                        message = "$function failed: $status",
                    ),
            )
    }

    /** The JSON transport's answer to a health check. */
    private class AnsweringRpc : SyncRpc {
        override suspend fun call(
            function: String,
            params: JsonObject,
        ): String = "{}"
    }

    /** The JSON transport's answer to a pull: a page with no events in it. */
    private class EventsPageRpc : SyncRpc {
        override suspend fun call(
            function: String,
            params: JsonObject,
        ): String = """{"events":[],"nextLsn":0,"hasMore":false}"""
    }

    /** The JSON transport's answer to a pull that cannot be read. */
    private class UnreadableEventsRpc : SyncRpc {
        override suspend fun call(
            function: String,
            params: JsonObject,
        ): String = """{"events":"not-a-list-of-events"}"""
    }

    /** The JSON transport that cannot reach the server. */
    private class UnreachableRpc : SyncRpc {
        override suspend fun call(
            function: String,
            params: JsonObject,
        ): String = error("The host is unreachable.")
    }

    /** The JSON transport whose request was cancelled. */
    private class CancellingRpc : SyncRpc {
        override suspend fun call(
            function: String,
            params: JsonObject,
        ): String = throw CancellationException("the caller left")
    }

    /** The JSON transport whose request timed out. */
    private class TimeoutRpc : SyncRpc {
        override suspend fun call(
            function: String,
            params: JsonObject,
        ): String = throw TimeoutFailure()
    }

    /** The binary transport's answer to a refused batch. */
    private class RefusingTransport : SyncBinaryTransport {
        override suspend fun post(
            path: String,
            body: ByteArray,
        ): SyncBinaryResponse =
            SyncBinaryResponse(
                status = 200,
                body =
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
                    ),
            )
    }

    /** The binary transport's answer that cannot be read as a batch answer. */
    private class UnreadableTransport : SyncBinaryTransport {
        override suspend fun post(
            path: String,
            body: ByteArray,
        ): SyncBinaryResponse = SyncBinaryResponse(status = 200, body = byteArrayOf(0x0A, 0x7F, 0x7F))
    }

    /** The binary transport's answer to a batch, as the server would. */
    private class AnsweringTransport : SyncBinaryTransport {
        override suspend fun post(
            path: String,
            body: ByteArray,
        ): SyncBinaryResponse =
            SyncBinaryResponse(
                status = 200,
                body =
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
                    ),
            )
    }

    /** The binary transport's answer with a status that is not a success. */
    private class StatusTransport(private val status: Int) : SyncBinaryTransport {
        override suspend fun post(
            path: String,
            body: ByteArray,
        ): SyncBinaryResponse = SyncBinaryResponse(status = status, body = ByteArray(0))
    }

    /** The binary transport's answer to a health check. */
    private class HealthTransport(private val ok: Boolean) : SyncBinaryTransport {
        override suspend fun post(
            path: String,
            body: ByteArray,
        ): SyncBinaryResponse =
            SyncBinaryResponse(
                status = 200,
                body = ProtoHealthResponse.ADAPTER.encode(ProtoHealthResponse(ok = ok)),
            )
    }

    /** The binary transport that cannot reach the server. */
    private class UnreachableTransport : SyncBinaryTransport {
        override suspend fun post(
            path: String,
            body: ByteArray,
        ): SyncBinaryResponse = error("The host is unreachable.")
    }

    /** The binary transport whose request was cancelled. */
    private class CancellingTransport : SyncBinaryTransport {
        override suspend fun post(
            path: String,
            body: ByteArray,
        ): SyncBinaryResponse = throw CancellationException("the caller left")
    }

    /** The binary transport whose request timed out. */
    private class TimeoutTransport : SyncBinaryTransport {
        override suspend fun post(
            path: String,
            body: ByteArray,
        ): SyncBinaryResponse = throw TimeoutFailure()
    }

    /**
     * A timeout that is not a cancellation.
     *
     * The transport's own timeout is a failure of the exchange - the request
     * was given up on - and not a cancelled coroutine: the caller is still
     * there, waiting for an answer that is not coming.
     */
    private class TimeoutFailure : Exception("The request timed out.")
}
