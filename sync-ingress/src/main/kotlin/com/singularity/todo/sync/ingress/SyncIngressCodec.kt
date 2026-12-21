package com.singularity.todo.sync.ingress

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.sync.BatchPushOutcome
import com.singularity.todo.core.sync.SyncContract
import com.singularity.todo.core.sync.binary.toBatchPushRequest
import com.singularity.todo.core.sync.binary.toProto
import com.singularity.todo.core.sync.binary.toProtoSnapshot
import com.singularity.todo.core.sync.eventsSincePayload
import com.singularity.todo.core.sync.profileSnapshotPayload
import com.singularity.todo.core.sync.readBatchPushOutcome
import com.singularity.todo.core.sync.readEventsPage
import com.singularity.todo.core.sync.readProfileSnapshot
import com.singularity.todo.core.sync.toRpcPayload
import com.singularity.todo.sync.proto.v1.MalformedValueException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import com.singularity.todo.sync.proto.v1.HealthRequest as ProtoHealthRequest
import com.singularity.todo.sync.proto.v1.HealthResponse as ProtoHealthResponse
import com.singularity.todo.sync.proto.v1.PullRequest as ProtoPullRequest
import com.singularity.todo.sync.proto.v1.PullResponse as ProtoPullResponse
import com.singularity.todo.sync.proto.v1.PushRequest as ProtoPushRequest
import com.singularity.todo.sync.proto.v1.PushResponse as ProtoPushResponse
import com.singularity.todo.sync.proto.v1.SnapshotRequest as ProtoSnapshotRequest
import com.singularity.todo.sync.proto.v1.SnapshotResponse as ProtoSnapshotResponse

/**
 * The ingress's whole job: bytes in, bytes out.
 *
 * ## The one rule
 *
 * Every argument this service sends is built by the SAME builder the JSON
 * transport uses - `core.sync.SyncRpcPayload`. So the database receives the
 * same arguments it has always received, and the merge, the idempotency
 * cache, the validation and the row-level policies are the ones that already
 * run. There is no second implementation of anything here: this file decodes,
 * hands over, and encodes the answer.
 *
 * ## Why the request is decoded into the protocol's own model
 *
 * Because the model is where the semantics live. The Protobuf request is
 * turned into the same `BatchPushRequest` the JSON client builds, and from
 * there the two paths are the same path. If the ingress built the JSON
 * arguments straight from the Protobuf fields, it would be a second reading of
 * the contract - and a contract read twice is read differently twice.
 *
 * ## Why a refusal is carried and not thrown
 *
 * The server refused the whole batch; nothing in it was applied. That is an
 * ANSWER, not a failure of the exchange: the Protobuf answer carries the
 * refusal, and the client turns it into the very same error the JSON client
 * throws. If the ingress threw instead, the client would see a transport
 * failure and could not tell "the server said no" from "the server was
 * unreachable" - and the first is a fact about the request while the second
 * is a fact about the network.
 */
class SyncIngressCodec(private val rpc: AuthenticatedSyncRpc) {
    /**
     * A batch of patches.
     */
    suspend fun push(
        body: ByteArray,
        authorization: String,
    ): ByteArray {
        val request = decode(body) { ProtoPushRequest.ADAPTER.decode(it) }
        val answer =
            rpc.call(
                "sync_batch_apply",
                request.toRpcPayloadOrRefuse(),
                authorization,
            )
        val outcome = readBatchPushOutcome(answer.asObject("the batch push response"))
        return when (outcome) {
            is BatchPushOutcome.Applied -> {
                ProtoPushResponse.ADAPTER.encode(
                    ProtoPushResponse(results = outcome.results.map { it.toProto() }),
                )
            }

            is BatchPushOutcome.Rejected -> {
                ProtoPushResponse.ADAPTER.encode(
                    ProtoPushResponse(rejection = outcome.rejection.toProto()),
                )
            }
        }
    }

    /**
     * A page of the event feed.
     */
    suspend fun pull(
        body: ByteArray,
        authorization: String,
    ): ByteArray {
        val request = decode(body) { ProtoPullRequest.ADAPTER.decode(it) }
        val capabilities = SyncContract.capabilitiesFromWire(request.capabilities)
        val answer =
            rpc.call(
                "sync_events_since",
                eventsSincePayload(request.since_lsn, request.limit, capabilities),
                authorization,
            )
        val page = readEventsPage(answer, request.since_lsn, request.limit)
        return ProtoPullResponse.ADAPTER.encode(page.toProto())
    }

    /**
     * The account's profile documents.
     *
     * The request is decoded and then nothing is read from it: the snapshot
     * is account-scoped, so the request carries no dimension and the server's
     * function takes no parameters. Decoding it anyway keeps the door honest
     * - a body that is not a snapshot request is refused here rather than
     * quietly treated as one.
     */
    suspend fun snapshot(
        body: ByteArray,
        authorization: String,
    ): ByteArray {
        decode(body) { ProtoSnapshotRequest.ADAPTER.decode(it) }
        val answer = rpc.call("sync_profile_snapshot", profileSnapshotPayload(), authorization)
        val snapshot = readProfileSnapshot(answer.asObject("the profile snapshot"))
        return ProtoSnapshotResponse.ADAPTER.encode(snapshot.toProtoSnapshot())
    }

    /**
     * The server's health, and whose account it sees.
     */
    suspend fun health(
        body: ByteArray,
        authorization: String,
    ): ByteArray {
        decode(body) { ProtoHealthRequest.ADAPTER.decode(it) }
        val answer = rpc.call("sync_health", JsonObject(emptyMap()), authorization)
        val health = answer.asObject("the health response")
        return ProtoHealthResponse.ADAPTER.encode(
            ProtoHealthResponse(
                ok = (health["ok"] as? JsonPrimitive)?.booleanOrNull ?: false,
                owner_id = (health["ownerId"] as? JsonPrimitive)?.content.orEmpty(),
                server_ts = (health["serverTs"] as? JsonPrimitive)?.longOrNull ?: 0L,
            ),
        )
    }

    /**
     * Decodes a body, and turns anything that is not the expected message
     * into a refusal.
     *
     * A body that does not decode is the CALLER's mistake, not the server's:
     * the answer is 400, and it says so.
     */
    @Suppress("TooGenericExceptionCaught") // the decoder fails in more ways than one, and the cause is kept
    private fun <T> decode(
        body: ByteArray,
        decode: (ByteArray) -> T,
    ): T =
        try {
            decode(body)
        } catch (e: Exception) {
            throw SyncIngressFailure(
                status = 400,
                message = "The request body is not a message this endpoint accepts.",
                cause = e,
            )
        }

    /**
     * The arguments of the RPC call, or a refusal of the request.
     *
     * A value the contract cannot turn into JSON without changing what it says
     * is the CALLER's mistake: the answer is 400, and the arguments are never
     * built - so a patch that carries such a value cannot be half applied.
     * The database is not asked anything about it.
     *
     * The same goes for a patch the protocol's own model refuses: a patch
     * that names a document type this build does not know, an operation that
     * says no operation at all, a patch with no logical clock to merge by.
     * Those are facts about the REQUEST, not about the thing behind the door,
     * so they are refused as 400 too - and the backend is never asked about
     * them, because a batch that carries one of them is not applied at all.
     */
    private fun ProtoPushRequest.toRpcPayloadOrRefuse(): JsonObject =
        try {
            toBatchPushRequest().toRpcPayload()
        } catch (e: MalformedValueException) {
            throw SyncIngressFailure(
                status = 400,
                message = "The request carries a document value that cannot be read: " + (e.message ?: ""),
                cause = e,
            )
        } catch (e: AppError.Validation) {
            throw SyncIngressFailure(
                status = 400,
                message = "The request carries a patch that cannot be read: " + (e.message ?: ""),
                cause = e,
            )
        }

    /**
     * The JSON the backend answered with, as an object.
     *
     * An answer that is not an object is the BACKEND's mistake, so the status
     * is 502: the ingress did its job and the thing behind it did not.
     */
    @Suppress("TooGenericExceptionCaught") // the parser fails in more ways than one, and the cause is kept
    private fun String.asObject(what: String): JsonObject {
        val element =
            try {
                Json.parseToJsonElement(this)
            } catch (e: Exception) {
                throw SyncIngressFailure(
                    status = 502,
                    message = "The sync backend answered with something that is not JSON.",
                    cause = e,
                )
            }
        return element as? JsonObject
            ?: throw SyncIngressFailure(
                status = 502,
                message = "The sync backend answered with a JSON " + what + " that is not an object.",
            )
    }
}
