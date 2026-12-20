package com.singularity.todo.core.sync.binary

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.sync.BatchPushRequest
import com.singularity.todo.core.sync.BatchPushResponse
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.ProfileSnapshot
import com.singularity.todo.core.sync.SyncApiClient
import com.singularity.todo.core.sync.SyncContract
import com.singularity.todo.core.sync.SyncEvent
import com.singularity.todo.core.sync.SyncEventsPage
import com.singularity.todo.core.sync.SyncOutboxEntity
import com.singularity.todo.core.sync.toAppError
import com.singularity.todo.sync.proto.v1.MalformedValueException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import com.singularity.todo.sync.proto.v1.HealthRequest as ProtoHealthRequest
import com.singularity.todo.sync.proto.v1.HealthResponse as ProtoHealthResponse
import com.singularity.todo.sync.proto.v1.PullRequest as ProtoPullRequest
import com.singularity.todo.sync.proto.v1.PullResponse as ProtoPullResponse
import com.singularity.todo.sync.proto.v1.PushRequest as ProtoPushRequest
import com.singularity.todo.sync.proto.v1.PushResponse as ProtoPushResponse
import com.singularity.todo.sync.proto.v1.SnapshotRequest as ProtoSnapshotRequest
import com.singularity.todo.sync.proto.v1.SnapshotResponse as ProtoSnapshotResponse

/**
 * [SyncApiClient] over the Protobuf wire.
 *
 * ## What it is
 *
 * The second transport, and nothing more: the same application behaviour
 * reached through the binary contract. It speaks the same protocol model the
 * JSON client speaks - the same [BatchPushRequest], the same [SyncEventsPage],
 * the same refusals - and it is handed to the engine through the same
 * [SyncApiClient] interface. So the engine cannot tell the two apart, and
 * that is the point: a second transport that the engine had to know about
 * would be a second engine.
 *
 * ## What it does NOT do
 *
 * It does not merge anything, it does not validate anything and it does not
 * decide what a refusal means. The merge is the server's, the validation is
 * the contract's, and a refusal becomes an error through the SAME
 * `toAppError()` the JSON client uses - so the two transports cannot
 * disagree about what a refusal is.
 *
 * ## Why there is no legacy shape
 *
 * The JSON transport has a legacy call shape because it has OLD clients:
 * a build from before capabilities existed sends no capability list and the
 * server answers in the old array shape. The Protobuf transport has no old
 * clients - the contract and the transport arrived together - so it always
 * speaks the capabilities-aware shape, and it always sends its capabilities.
 * That is a difference between the two transports' HISTORY, not between their
 * behaviour: both read the same page, with the same cursor rules.
 */
class ProtobufSyncApiClient(
    private val transport: SyncBinaryTransport,
    private val metrics: SyncTransportMetrics = SyncTransportMetrics(),
) : SyncApiClient {
    // No-op: production has no use for a post-batchPush callback.
    override var onBeforeResponseLoop: (
        pending: MutableList<SyncOutboxEntity>,
        response: BatchPushResponse,
    ) -> Unit = { _, _ -> }

    override suspend fun batchPush(request: BatchPushRequest): BatchPushResponse =
        measured(SyncTransportMetrics.PUSH) {
            val proto = request.toProto()
            val body = ProtoPushRequest.ADAPTER.encode(proto)
            val answer = call(SyncBinaryPaths.PUSH, body)
            val response = readAnswer { ProtoPushResponse.ADAPTER.decode(answer) }
            val rejection = response.rejection
            if (rejection != null) {
                // The very same refusal the JSON client would have thrown. The
                // batch was not applied and the queued work is still queued.
                throw Refused(rejection.toBatchRejection().toAppError())
            }
            BatchPushResponse(
                results = readAnswer { response.results.map { it.toPatchResult() } },
            )
        }

    override suspend fun getEventsSince(
        sinceLsn: Long,
        limit: Int,
    ): List<SyncEvent> = getEventsSincePage(sinceLsn, limit, SyncContract.CURRENT_CAPABILITIES).events

    override suspend fun getEventsSincePage(
        sinceLsn: Long,
        limit: Int,
        capabilities: Set<DocType>,
    ): SyncEventsPage =
        measured(SyncTransportMetrics.PULL) {
            val request = toPullRequest(sinceLsn, limit, capabilities)
            val body = ProtoPullRequest.ADAPTER.encode(request)
            val answer = call(SyncBinaryPaths.PULL, body)
            readAnswer { ProtoPullResponse.ADAPTER.decode(answer).toSyncEventsPage(sinceLsn) }
        }

    override suspend fun getProfileSnapshot(): ProfileSnapshot =
        measured(SyncTransportMetrics.SNAPSHOT) {
            val body = ProtoSnapshotRequest.ADAPTER.encode(ProtoSnapshotRequest())
            val answer = call(SyncBinaryPaths.SNAPSHOT, body)
            readAnswer { ProtoSnapshotResponse.ADAPTER.decode(answer).toProfileSnapshot() }
        }

    /**
     * The health of the server, over the binary wire.
     *
     * The question is asked honestly: the answer names the account the server
     * saw, so a client can tell "the server is there" from "the server is
     * there and it knows who I am". A transport that answered `ok` without
     * asking would be a guess.
     */
    override suspend fun testConnection(): Result<Unit> =
        runCatchingCancellable {
            measured(SyncTransportMetrics.HEALTH) {
                val body = ProtoHealthRequest.ADAPTER.encode(ProtoHealthRequest())
                val answer = call(SyncBinaryPaths.HEALTH, body)
                val health = readAnswer { ProtoHealthResponse.ADAPTER.decode(answer) }
                if (!health.ok) {
                    // The server answered, and the answer was "not healthy".
                    // That is not a successful health check, and it is not a
                    // transport failure either: the server refused to say it
                    // is well.
                    throw Refused(
                        AppError.Network(
                            "The sync server answered that it is not healthy.",
                            code = REJECTED_CODE,
                        ),
                    )
                }
            }
        }

    /**
     * Remote configuration is not served by this schema, exactly as on the
     * JSON transport. See [com.singularity.todo.core.sync.SupabaseSyncApiClient.getRemoteConfig].
     */
    override suspend fun getRemoteConfig(): JsonObject? = null

    /**
     * The operation, and the ONE outcome it is counted as.
     *
     * Everything an operation can end in is decided here, in one place:
     *
     *  - it answered, and the answer was read as a success - `ok`;
     *  - the server answered that it will not carry the operation out - `rejected`;
     *  - the answer arrived but is not an answer this endpoint gives - `malformed`;
     *  - the answer arrived with a non-2xx status - `http_<status>`;
     *  - the answer never came - `failed`.
     *
     * A 2xx is NOT a success on its own: the answer has to be decoded and
     * understood, and a server that answers `200` with a refusal has refused
     * the operation. Recording `ok` when the bytes arrived would put a lie
     * into the counters the rollout is measured by.
     *
     * Exactly one outcome is recorded per operation - the counters of one
     * operation always add up to one - and a cancellation records none: a
     * coroutine that was cancelled is not a failed request.
     */
    @Suppress("TooGenericExceptionCaught") // the transport fails in more ways than one, and the cause is kept
    private suspend fun <T> measured(
        operation: String,
        block: suspend () -> T,
    ): T =
        try {
            val result = block()
            metrics.record(SyncTransportMetrics.PROTOBUF_WIRE, operation, SyncTransportMetrics.OK)
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpStatusFailure) {
            metrics.record(
                SyncTransportMetrics.PROTOBUF_WIRE,
                operation,
                SyncTransportMetrics.httpOutcome(e.status),
            )
            throw AppError.Network(
                "The sync ingress answered HTTP " + e.status + ".",
                code = REJECTED_CODE,
                cause = e,
            )
        } catch (e: Refused) {
            metrics.record(SyncTransportMetrics.PROTOBUF_WIRE, operation, SyncTransportMetrics.REJECTED)
            throw e.error
        } catch (e: AppError) {
            metrics.record(SyncTransportMetrics.PROTOBUF_WIRE, operation, outcomeOf(e))
            throw e
        } catch (e: Exception) {
            metrics.record(SyncTransportMetrics.PROTOBUF_WIRE, operation, SyncTransportMetrics.FAILED)
            throw AppError.Network(
                "The sync ingress failed: " + (e.message ?: e::class.simpleName),
                code = REJECTED_CODE,
                cause = e,
            )
        }

    /**
     * The outcome an error is counted as.
     *
     * An answer this build cannot read is `malformed`; everything else that
     * failed on the way is `failed`. The two are different failures - one is
     * a broken answer, the other a broken way - and the rollout dashboard has
     * to be able to tell them apart.
     */
    private fun outcomeOf(error: AppError): String =
        if (error.code == SyncTransportMetrics.MALFORMED_RESPONSE_CODE) {
            SyncTransportMetrics.MALFORMED
        } else {
            SyncTransportMetrics.FAILED
        }

    /**
     * The answer, read.
     *
     * An answer that is not the message this endpoint answers with, or a value
     * in it that cannot be read as a document value, is refused WHOLE: a batch
     * that cannot be read is not applied half, and the queued patches stay
     * queued. The code is the one the JSON transport uses for the same thing,
     * so the two transports report one failure and not two.
     */
    @Suppress("TooGenericExceptionCaught") // the answer fails in more ways than one, and the cause is kept
    private inline fun <T> readAnswer(read: () -> T): T =
        try {
            read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: AppError) {
            throw e
        } catch (e: MalformedValueException) {
            // The answer carried a document value this build cannot read. It
            // is refused whole: a batch that cannot be read is not applied
            // half, and the queued work stays queued.
            throw AppError.Network(
                "The sync ingress answered with a document value this build cannot read.",
                code = SyncTransportMetrics.MALFORMED_RESPONSE_CODE,
                cause = e,
            )
        } catch (e: Exception) {
            throw AppError.Network(
                "The sync ingress answered with something that is not the answer this endpoint gives.",
                code = SyncTransportMetrics.MALFORMED_RESPONSE_CODE,
                cause = e,
            )
        }

    /**
     * The exchange, with the failures turned into the project's vocabulary.
     *
     * A cancellation passes through untouched: a coroutine cancelled
     * mid-request is not a failed request, and reporting it as one puts a
     * spurious failure into the crash reporter every time a sync is
     * superseded.
     */
    @Suppress("TooGenericExceptionCaught") // the transport fails in more ways than one, and the cause is kept
    private suspend fun call(
        path: String,
        body: ByteArray,
    ): ByteArray =
        try {
            val response = transport.post(path, body)
            if (!response.isSuccess) {
                // The status is part of the outcome: `401`, `413` and `503`
                // are three different things, and the counter has to keep
                // them apart.
                throw HttpStatusFailure(response.status)
            }
            response.body
        } catch (e: CancellationException) {
            throw e
        } catch (e: AppError) {
            throw e
        } catch (e: HttpStatusFailure) {
            // The status is the outcome, and the caller turns it into the
            // error the user sees. It must not be flattened into "the
            // ingress failed".
            throw e
        } catch (e: Exception) {
            throw AppError.Network(
                "The sync ingress failed: " + (e.message ?: e::class.simpleName),
                code = REJECTED_CODE,
                cause = e,
            )
        }

    private companion object {
        /**
         * The code the dashboard groups this transport's failures under.
         *
         * The same code the JSON transport uses: a failure of the sync
         * transport is one group, and splitting it by wire would make the
         * rollout dashboard say "the Protobuf transport has errors" when what
         * it means is "the sync transport has errors".
         */
        const val REJECTED_CODE = "sync.rpc_failed"
    }

    /**
     * The answer arrived with a status that is not a success.
     *
     * The status is kept, because it is the outcome: `401`, `413` and `503`
     * are three different things, and the rollout's counters have to be able
     * to tell them apart.
     */
    private class HttpStatusFailure(val status: Int) : Exception("The sync ingress answered HTTP " + status + ".")

    /**
     * The server read the request and answered that it will not carry the
     * operation out.
     *
     * The error is carried, not created: the refusal the JSON client throws
     * and the refusal this one throws are the SAME error, with the same code,
     * so the dashboard has one group for it and not one per transport.
     */
    private class Refused(val error: AppError) : Exception(error.message)
}
