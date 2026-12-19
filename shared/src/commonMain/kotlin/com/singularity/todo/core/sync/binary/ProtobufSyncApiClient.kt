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

    override suspend fun batchPush(request: BatchPushRequest): BatchPushResponse {
        val proto = request.toProto()
        val body = ProtoPushRequest.ADAPTER.encode(proto)
        val answer = call(SyncBinaryPaths.PUSH, "push", body)
        val response = readAnswer("push") { ProtoPushResponse.ADAPTER.decode(answer) }
        val rejection = response.rejection
        if (rejection != null) {
            // The very same refusal the JSON client would have thrown. The
            // batch was not applied and the queued work is still queued.
            throw rejection.toBatchRejection().toAppError()
        }
        return BatchPushResponse(
            results = readAnswer("push") { response.results.map { it.toPatchResult() } },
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
    ): SyncEventsPage {
        val request = toPullRequest(sinceLsn, limit, capabilities)
        val body = ProtoPullRequest.ADAPTER.encode(request)
        val answer = call(SyncBinaryPaths.PULL, "pull", body)
        return readAnswer("pull") { ProtoPullResponse.ADAPTER.decode(answer).toSyncEventsPage(sinceLsn) }
    }

    override suspend fun getProfileSnapshot(): ProfileSnapshot {
        val body = ProtoSnapshotRequest.ADAPTER.encode(ProtoSnapshotRequest())
        val answer = call(SyncBinaryPaths.SNAPSHOT, "snapshot", body)
        return readAnswer("snapshot") { ProtoSnapshotResponse.ADAPTER.decode(answer).toProfileSnapshot() }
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
            val body = ProtoHealthRequest.ADAPTER.encode(ProtoHealthRequest())
            val answer = call(SyncBinaryPaths.HEALTH, "health", body)
            val health = readAnswer("health") { ProtoHealthResponse.ADAPTER.decode(answer) }
            if (!health.ok) {
                throw AppError.Network(
                    "The sync server answered that it is not healthy.",
                    code = REJECTED_CODE,
                )
            }
        }

    /**
     * Remote configuration is not served by this schema, exactly as on the
     * JSON transport. See [com.singularity.todo.core.sync.SupabaseSyncApiClient.getRemoteConfig].
     */
    override suspend fun getRemoteConfig(): JsonObject? = null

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
    private suspend inline fun <T> readAnswer(
        operation: String,
        read: () -> T,
    ): T =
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
            metrics.record(TRANSPORT, operation, "malformed")
            throw AppError.Network(
                "The sync ingress answered with a document value this build cannot read.",
                code = MALFORMED_RESPONSE_CODE,
                cause = e,
            )
        } catch (e: Exception) {
            metrics.record(TRANSPORT, operation, "malformed")
            throw AppError.Network(
                "The sync ingress answered with something that is not the answer this endpoint gives.",
                code = MALFORMED_RESPONSE_CODE,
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
        operation: String,
        body: ByteArray,
    ): ByteArray =
        try {
            val response = transport.post(path, body)
            if (!response.isSuccess) {
                metrics.record(TRANSPORT, operation, "http_" + response.status)
                throw AppError.Network(
                    "The sync ingress answered HTTP " + response.status + ".",
                    code = REJECTED_CODE,
                )
            }
            metrics.record(TRANSPORT, operation, "ok")
            response.body
        } catch (e: CancellationException) {
            throw e
        } catch (e: AppError) {
            throw e
        } catch (e: Exception) {
            metrics.record(TRANSPORT, operation, "failed")
            throw AppError.Network(
                "The sync ingress failed: " + (e.message ?: e::class.simpleName),
                code = REJECTED_CODE,
                cause = e,
            )
        }

    private companion object {
        /**
         * The name this transport is counted under.
         *
         * The one the JSON client counts itself under, so that the two
         * numbers are comparable in one table.
         */
        const val TRANSPORT = "protobuf"

        /**
         * The code the dashboard groups this transport's failures under.
         *
         * The same code the JSON transport uses: a failure of the sync
         * transport is one group, and splitting it by wire would make the
         * rollout dashboard say "the Protobuf transport has errors" when what
         * it means is "the sync transport has errors".
         */
        const val REJECTED_CODE = "sync.rpc_failed"

        /**
         * The code a malformed answer is counted under.
         *
         * The same code the JSON transport uses for an answer it cannot read:
         * the two transports answer the same failure the same way, so the
         * rollout dashboard has one group and not two.
         */
        const val MALFORMED_RESPONSE_CODE = "sync.malformed_response"
    }
}
