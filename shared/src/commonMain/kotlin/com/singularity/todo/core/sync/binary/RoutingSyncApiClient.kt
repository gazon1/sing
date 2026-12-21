package com.singularity.todo.core.sync.binary

import com.singularity.todo.core.sync.BatchPushRequest
import com.singularity.todo.core.sync.BatchPushResponse
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.ProfileSnapshot
import com.singularity.todo.core.sync.SyncApiClient
import com.singularity.todo.core.sync.SyncEvent
import com.singularity.todo.core.sync.SyncEventsPage
import com.singularity.todo.core.sync.SyncOutboxEntity
import kotlinx.serialization.json.JsonObject

/**
 * The application's sync client: the binary wire when the project has an
 * ingress, the JSON wire when it does not.
 *
 * ## What it decides and what it does not
 *
 * It decides ONE thing - which wire a request goes out on - and it decides it
 * from one fact: whether the project this app is pointed at has a binary
 * ingress. It merges nothing, resolves no conflict and interprets no refusal;
 * each of those belongs to the wire's own client, which is the same client the
 * engine has always talked to.
 *
 * ## Why the decision is per request and not per process
 *
 * The ingress address is configured together with the project, and a project
 * can be reconfigured while the app is running. A decision made once at
 * startup would keep talking to a service that is no longer there (or keep
 * refusing to talk to one that is), and the user would see sync that broke at
 * a moment they did not cause.
 *
 * ## Why the fallback is not a silent downgrade
 *
 * A project without an ingress has no binary wire, and the JSON wire is the
 * only wire it has. That is not a degraded mode - it is the only mode this
 * project has. The binary wire becomes the only wire when the ingress is
 * deployed and its removal from the app is the last step of the transition
 * (see `docs/decisions/2026-12-18-the-app-syncs-over-the-binary-wire.md`).
 */
class RoutingSyncApiClient(
    private val json: SyncApiClient,
    private val protobuf: SyncApiClient,
    private val ingressConfigured: suspend () -> Boolean,
) : SyncApiClient {
    /**
     * The seam for mutations that happen while a request is on the wire.
     *
     * It is set on both clients, because which one will answer is decided per
     * request: a callback set on only one of them would work until the first
     * request that went out on the other wire, and then stop working.
     */
    override var onBeforeResponseLoop: (
        pending: MutableList<SyncOutboxEntity>,
        response: BatchPushResponse,
    ) -> Unit = { _, _ -> }
        set(value) {
            field = value
            json.onBeforeResponseLoop = value
            protobuf.onBeforeResponseLoop = value
        }

    override suspend fun batchPush(request: BatchPushRequest): BatchPushResponse = client().batchPush(request)

    override suspend fun getEventsSince(
        sinceLsn: Long,
        limit: Int,
    ): List<SyncEvent> = client().getEventsSince(sinceLsn, limit)

    override suspend fun getEventsSincePage(
        sinceLsn: Long,
        limit: Int,
        capabilities: Set<DocType>,
    ): SyncEventsPage = client().getEventsSincePage(sinceLsn, limit, capabilities)

    override suspend fun getProfileSnapshot(): ProfileSnapshot = client().getProfileSnapshot()

    override suspend fun testConnection(): Result<Unit> = client().testConnection()

    override suspend fun getRemoteConfig(): JsonObject? = client().getRemoteConfig()

    /** The client this request goes out on. */
    private suspend fun client(): SyncApiClient = if (ingressConfigured()) protobuf else json
}
