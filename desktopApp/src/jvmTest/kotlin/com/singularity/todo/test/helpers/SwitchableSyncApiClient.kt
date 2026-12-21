package com.singularity.todo.test.helpers

import com.singularity.todo.core.sync.BatchPushRequest
import com.singularity.todo.core.sync.BatchPushResponse
import com.singularity.todo.core.sync.DeviceRegistration
import com.singularity.todo.core.sync.DeviceRegistrySnapshot
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.ProfileSnapshot
import com.singularity.todo.core.sync.SyncApiClient
import com.singularity.todo.core.sync.SyncDeviceApi
import com.singularity.todo.core.sync.SyncEvent
import com.singularity.todo.core.sync.SyncEventsPage
import com.singularity.todo.core.sync.SyncOutboxEntity
import kotlinx.serialization.json.JsonObject
import java.io.IOException

/**
 * A transport that can be switched off, and can flap.
 *
 * The production transport is not touched: this sits in front of it and answers
 * or refuses on the test's word. A carrier needs three states the real network
 * cannot be asked for on demand:
 *
 * - **offline** — the request never leaves, so the work queues up;
 * - **flapping** — every Nth call reaches the server and the answer is lost, so
 *   the client retries what the server already has;
 * - **online** — the delegate answers, and the test is about the sync and not
 *   about the seam.
 *
 * @param delegate the transport that answers when this one lets it.
 */
class SwitchableSyncApiClient(private val delegate: SyncApiClient) :
    SyncApiClient,
    SyncDeviceApi {
    private val deviceDelegate: SyncDeviceApi
        get() = delegate as? SyncDeviceApi ?: error("the delegate does not implement SyncDeviceApi")
    override var onBeforeResponseLoop: (
        pending: MutableList<SyncOutboxEntity>,
        response: BatchPushResponse,
    ) -> Unit = { _, _ -> }

    /** Whether the transport answers. Offline means the request never leaves. */
    var online: Boolean = true

    /**
     * Loses the answer of every Nth call — the connection that comes and goes.
     * Null never flaps.
     *
     * The call itself is made: the server has the work, and the client never
     * hears about it. That is the case a retry has to survive, and the one a
     * duplicated row on the other device comes from.
     */
    var failEveryNth: Int? = null
        set(value) {
            field = value
            flapCalls = 0
        }

    /** How many calls have reached this transport. */
    var calls: Int = 0
        private set

    /** How many calls have been made since the flap mode was armed. */
    private var flapCalls: Int = 0

    override suspend fun batchPush(request: BatchPushRequest): BatchPushResponse {
        gate()
        val response = delegate.batchPush(request)
        loseAnswer()
        return response
    }

    override suspend fun getEventsSince(
        sinceLsn: Long,
        limit: Int,
    ): List<SyncEvent> {
        gate()
        val events = delegate.getEventsSince(sinceLsn, limit)
        loseAnswer()
        return events
    }

    override suspend fun getEventsSincePage(
        sinceLsn: Long,
        limit: Int,
        capabilities: Set<DocType>,
    ): SyncEventsPage {
        gate()
        val page = delegate.getEventsSincePage(sinceLsn, limit, capabilities)
        loseAnswer()
        return page
    }

    override suspend fun getProfileSnapshot(): ProfileSnapshot {
        gate()
        val snapshot = delegate.getProfileSnapshot()
        loseAnswer()
        return snapshot
    }

    override suspend fun registerDevice(registration: DeviceRegistration) {
        gate()
        deviceDelegate.registerDevice(registration)
        loseAnswer()
    }

    override suspend fun listDevices(): DeviceRegistrySnapshot {
        gate()
        val snapshot = deviceDelegate.listDevices()
        loseAnswer()
        return snapshot
    }

    override suspend fun deleteDevice(deviceId: String): Boolean {
        gate()
        val deleted = deviceDelegate.deleteDevice(deviceId)
        loseAnswer()
        return deleted
    }

    /** A connection test answers with a failure rather than throwing. */
    override suspend fun testConnection(): Result<Unit> {
        calls += 1
        return if (online) delegate.testConnection() else Result.failure(IOException("the connection is down"))
    }

    override suspend fun getRemoteConfig(): JsonObject? {
        gate()
        val config = delegate.getRemoteConfig()
        loseAnswer()
        return config
    }

    /** Counts the call and refuses it if the transport is down. */
    private fun gate() {
        calls += 1
        if (!online) throw IOException("the connection is down")
    }

    /** Loses the answer of every Nth call, when the flap mode is armed. */
    private fun loseAnswer() {
        val every = failEveryNth ?: return
        flapCalls += 1
        if (every > 0 && flapCalls % every == 0) throw IOException("the answer was lost")
    }
}
