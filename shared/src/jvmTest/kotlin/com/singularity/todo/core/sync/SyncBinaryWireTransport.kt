package com.singularity.todo.core.sync

import com.singularity.todo.core.sync.binary.SyncBinaryPaths
import com.singularity.todo.core.sync.binary.SyncBinaryResponse
import com.singularity.todo.core.sync.binary.SyncBinaryTransport
import com.singularity.todo.sync.proto.v1.HealthResponse as ProtoHealthResponse
import com.singularity.todo.sync.proto.v1.PatchResult as ProtoPatchResult
import com.singularity.todo.sync.proto.v1.PullResponse as ProtoPullResponse
import com.singularity.todo.sync.proto.v1.PushRequest as ProtoPushRequest
import com.singularity.todo.sync.proto.v1.PushResponse as ProtoPushResponse
import com.singularity.todo.sync.proto.v1.SnapshotResponse as ProtoSnapshotResponse

/**
 * A binary wire that answers what the test says it should.
 *
 * The transport is the port the Protobuf client talks through: bytes in, bytes
 * out, and nothing else. A test that drives the sync engine over this wire is
 * driving the REAL client - the one that decodes the contract and maps it onto
 * the protocol - and only the server behind the wire is a stand-in.
 *
 * That is the point of the wire being a port: the scenario the test cares about
 * is the one the client is responsible for, and the client's responsibility is
 * to turn an answer into the protocol's own model. A fake of [SyncApiClient]
 * would hand the engine the model directly and prove nothing about the wire.
 */
internal class SyncBinaryWireTransport(
    private val refusal: String? = null,
    private val page: ProtoPullResponse = ProtoPullResponse(next_lsn = 0L, has_more = false),
) : SyncBinaryTransport {
    /** Every push that reached the wire, decoded. */
    val pushes = mutableListOf<ProtoPushRequest>()

    override suspend fun post(
        path: String,
        body: ByteArray,
    ): SyncBinaryResponse =
        when (path) {
            SyncBinaryPaths.PUSH -> {
                refuse(body)
            }

            SyncBinaryPaths.PULL -> {
                SyncBinaryResponse(200, ProtoPullResponse.ADAPTER.encode(page))
            }

            SyncBinaryPaths.SNAPSHOT -> {
                SyncBinaryResponse(200, ProtoSnapshotResponse.ADAPTER.encode(ProtoSnapshotResponse()))
            }

            SyncBinaryPaths.HEALTH -> {
                SyncBinaryResponse(200, ProtoHealthResponse.ADAPTER.encode(ProtoHealthResponse(ok = true)))
            }

            else -> {
                SyncBinaryResponse(404, ByteArray(0))
            }
        }

    /**
     * The batch that arrived, and the answer it gets.
     *
     * The refusal is per patch, because that is how the server answers: one
     * patch refused for good. The patch ids come from the request that arrived,
     * so the test does not have to know them in advance - and a client that
     * lost an id on the way out would fail the test rather than pass it.
     */
    private fun refuse(body: ByteArray): SyncBinaryResponse {
        val request = ProtoPushRequest.ADAPTER.decode(body)
        pushes += request
        val answer =
            ProtoPushResponse(
                results =
                    request.patches.map { patch ->
                        ProtoPatchResult(
                            patch_id = patch.patch_id,
                            ok = false,
                            error = refusal,
                        )
                    },
            )
        return SyncBinaryResponse(200, ProtoPushResponse.ADAPTER.encode(answer))
    }
}
