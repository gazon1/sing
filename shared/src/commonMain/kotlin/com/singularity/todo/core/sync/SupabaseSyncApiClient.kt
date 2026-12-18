package com.singularity.todo.core.sync

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.TransportException
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.error.transportError
import com.singularity.todo.core.sync.binary.SyncTransportMetrics
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject

/**
 * [SyncApiClient] over the project's Postgres RPC functions.
 *
 * ## The failure contract
 *
 * Every method reports a transport failure as an [AppError] rather than letting
 * the vendor's exception escape. A raw `RestException` says "HTTP 401" and
 * nothing about what the app should do, whereas the sync engine's caller — and
 * the crash reporter above it — groups failures by [AppError.code]. An error type
 * that changes shape with the SDK's version is not one a dashboard can group by.
 * The original exception is kept as the cause, so a stack trace survives.
 *
 * This is also the one place in the project entitled to catch something it cannot
 * name. A transport boundary is exactly where an unknown throwable is expected —
 * the SDK, Ktor and the platform socket layer each have their own — and the catch
 * does not recover: it converts and re-throws as a typed error. A narrower catch
 * here would let a timeout escape as a timeout and reach the crash reporter as
 * whatever the SDK happened to call it this release.
 *
 * [testConnection] is the exception, and deliberately: it answers a question and
 * returns `Result` rather than throwing, because "can we reach the server" is
 * asked as a question.
 *
 * ## Reading, not deciding
 *
 * What the bytes mean lives in `SyncWire.kt`. This class decides what a failure
 * means and which function to call; the other file decides what a field is called
 * and what an absent one defaults to.
 */
class SupabaseSyncApiClient(
    private val rpc: SyncRpc,
    /**
     * The counters the rollout is measured by.
     *
     * The JSON wire counts itself the same way the binary wire does, so that
     * "how much of the traffic is binary" is a question two counters answer
     * and not a question about two different measurement systems.
     */
    private val metrics: SyncTransportMetrics = SyncTransportMetrics(),
) : SyncApiClient,
    SyncDeviceApi {
    // No-op: production has no use for a post-batchPush callback.
    override var onBeforeResponseLoop: (
        pending: MutableList<SyncOutboxEntity>,
        response: BatchPushResponse,
    ) -> Unit = { _, _ -> }

    override suspend fun batchPush(request: BatchPushRequest): BatchPushResponse {
        val body =
            callRpc("sync_batch_apply") { function ->
                rpc.call(function, request.toRpcPayload())
            }
        // A refused batch is a failure, not an empty answer: nothing in it was
        // applied, and the queued work is still queued.
        return when (val outcome = readBatchPushOutcome(body.readObject("the batch push response"))) {
            is BatchPushOutcome.Applied -> {
                metrics.record(JSON_WIRE, PUSH, OK)
                BatchPushResponse(results = outcome.results)
            }

            is BatchPushOutcome.Rejected -> {
                metrics.record(JSON_WIRE, PUSH, REJECTED)
                throw outcome.rejection.toAppError()
            }
        }
    }

    override suspend fun getEventsSince(
        sinceLsn: Long,
        limit: Int,
    ): List<SyncEvent> {
        val body =
            callRpc("sync_events_since") { function ->
                rpc.call(function, legacyEventsSincePayload(sinceLsn, limit))
            }
        val array =
            body.readJson("the event feed") as? JsonArray
                ?: throw malformed("the event feed was not a list; the cursor cannot advance past it")
        val events = array.map { it.jsonObject.toSyncEvent() }
        metrics.record(JSON_WIRE, PULL, OK)
        return events
    }

    override suspend fun getEventsSincePage(
        sinceLsn: Long,
        limit: Int,
        capabilities: Set<DocType>,
    ): SyncEventsPage {
        val body =
            callRpc("sync_events_since") { function ->
                rpc.call(function, eventsSincePayload(sinceLsn, limit, capabilities))
            }
        return readEventsPage(body, sinceLsn, limit)
    }

    override suspend fun getProfileSnapshot(): ProfileSnapshot {
        val body =
            callRpc("sync_profile_snapshot") { function ->
                rpc.call(function, profileSnapshotPayload())
            }.readObject("the profile snapshot")
        val snapshot = readProfileSnapshot(body)
        metrics.record(JSON_WIRE, SNAPSHOT, OK)
        return snapshot
    }

    override suspend fun registerDevice(registration: DeviceRegistration) {
        val body =
            callRpc("sync_register_device") { function ->
                rpc.call(
                    function,
                    buildJsonObject {
                        put("p_device_id", JsonPrimitive(registration.deviceId))
                        put("p_device_name", JsonPrimitive(registration.deviceName))
                        put("p_platform", JsonPrimitive(registration.platform.wireName))
                        put("p_app_version", JsonPrimitive(registration.appVersion))
                        put("p_protocol_version", JsonPrimitive(registration.protocolVersion))
                        put(
                            "p_capabilities",
                            buildJsonArray {
                                registration.capabilities.sorted().forEach { key -> add(JsonPrimitive(key)) }
                            },
                        )
                    },
                )
            }
        body.readObject("the device registration response")
    }

    override suspend fun listDevices(): DeviceRegistrySnapshot {
        val body =
            callRpc("sync_list_devices") { function ->
                rpc.call(function, JsonObject(emptyMap()))
            }.readObject("the device registry")
        val devices =
            body.requiredArray("devices", "the device registry").map { element ->
                val obj = element as? JsonObject ?: throw malformed("the device registry contains a non-object device")
                obj.toRegisteredDevice()
            }
        val legacy =
            when (val raw = body["legacyObservation"]) {
                null, is kotlinx.serialization.json.JsonNull -> {
                    null
                }

                is JsonObject -> {
                    raw.toLegacyObservation()
                }

                is JsonArray, is JsonPrimitive -> {
                    throw malformed("the device registry has a 'legacyObservation' that is not an object")
                }
            }
        return DeviceRegistrySnapshot(devices = devices, legacyObservation = legacy)
    }

    override suspend fun deleteDevice(deviceId: String): Boolean {
        val body =
            callRpc("sync_delete_device") { function ->
                rpc.call(function, buildJsonObject { put("p_device_id", JsonPrimitive(deviceId)) })
            }.readObject("the device deletion response")
        return body.optionalBoolean("deleted")
            ?: throw malformed("the device deletion response has no boolean 'deleted'")
    }

    override suspend fun testConnection(): Result<Unit> =
        runCatchingCancellable {
            callRpc("sync_health") { function -> rpc.call(function, JsonObject(emptyMap())) }
        }

    /**
     * Remote configuration is not served by this schema.
     *
     * The AI feature's model and tool flags are read through this method, and the
     * contract has always allowed `null` for "nothing is configured" — the cache
     * then keeps its last-known-good snapshot, or its defaults. The sync schema
     * has no configuration table and no function that would return one, so `null`
     * is the accurate answer rather than a placeholder for forgotten work: there
     * is no server-side source to read, and inventing a table here would be the
     * AI feature's decision to make in its own change.
     */
    override suspend fun getRemoteConfig(): JsonObject? = null

    /**
     * Runs the call, converting anything thrown by the transport into [AppError].
     *
     * Cancellation passes through untouched: a coroutine cancelled mid-request is
     * not a failed request, and reporting it as one puts a spurious
     * `sync.rpc_failed` into the crash reporter every time a sync is superseded.
     *
     * A classified failure keeps its class: a refused identity is
     * `sync.unauthorized`, a function that is not in the schema cache is
     * `sync.not_found`, a call that never arrived is `sync.network_failed`. The
     * dashboard groups by the code, and one group for all four is how "the anon
     * key went instead of the user's token" and "the row-level policy refused the
     * write" ended up in the same place.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun callRpc(
        function: String,
        call: suspend (String) -> String,
    ): String =
        try {
            call(function)
        } catch (e: CancellationException) {
            throw e
        } catch (e: AppError) {
            throw e
        } catch (e: TransportException) {
            metrics.record(JSON_WIRE, operationOf(function), FAILED)
            throw transportError(
                area = "sync",
                failure = e.failure,
                message = e.message ?: "$function failed",
                cause = e,
                rejectedCode = REJECTED_CODE,
            )
        } catch (e: Exception) {
            metrics.record(JSON_WIRE, operationOf(function), FAILED)
            throw AppError.Network(
                "$function failed: ${e.message ?: e::class.simpleName}",
                code = REJECTED_CODE,
                cause = e,
            )
        }

    /**
     * The counter's name for a server function.
     *
     * The counters speak about operations - push, pull, snapshot - and not
     * about server functions: the function names are the server's vocabulary
     * and may change, while the operations are the ones a person reads a
     * dashboard by.
     */
    private fun operationOf(function: String): String =
        when (function) {
            "sync_batch_apply" -> PUSH
            "sync_events_since" -> PULL
            "sync_profile_snapshot" -> SNAPSHOT
            else -> HEALTH
        }

    private companion object {
        /** The name this transport counts itself under. */
        const val JSON_WIRE = "json"

        const val PUSH = "push"
        const val PULL = "pull"
        const val SNAPSHOT = "snapshot"
        const val HEALTH = "health"

        const val OK = "ok"
        const val REJECTED = "rejected"
        const val FAILED = "failed"

        /**
         * The code for the class that means "something else went wrong".
         *
         * The name is the one the dashboard already groups under, and renaming
         * it would split a group that is one defect into four.
         */
        const val REJECTED_CODE = "sync.rpc_failed"
    }
}
