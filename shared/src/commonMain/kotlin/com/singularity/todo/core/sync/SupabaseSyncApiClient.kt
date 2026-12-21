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
        val outcome =
            readAnswer(PUSH) {
                readBatchPushOutcome(body.readObject("the batch push response"))
            }
        return when (outcome) {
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
        val events =
            readAnswer(PULL) {
                val array =
                    body.readJson("the event feed") as? JsonArray
                        ?: throw malformed("the event feed was not a list; the cursor cannot advance past it")
                array.map { it.jsonObject.toSyncEvent() }
            }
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
        // The success counter is written HERE, after the page was read and
        // understood - and not where the bytes arrived. A page this build
        // cannot read is a `malformed` outcome, not a pull that worked, and a
        // counter that said otherwise would count the same pull twice.
        val page = readAnswer(PULL) { readEventsPage(body, sinceLsn, limit) }
        metrics.record(JSON_WIRE, PULL, OK)
        return page
    }

    override suspend fun getProfileSnapshot(): ProfileSnapshot {
        val body =
            callRpc("sync_profile_snapshot") { function ->
                rpc.call(function, profileSnapshotPayload())
            }
        val snapshot =
            readAnswer(SNAPSHOT) {
                readProfileSnapshot(body.readObject("the profile snapshot"))
            }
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
            // The health check succeeded: the server answered, and the answer
            // was a health. The counter is recorded here, and not where the
            // bytes arrived - an answer that cannot be read is not a health
            // check that worked.
            metrics.record(JSON_WIRE, HEALTH, OK)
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
     *
     * The HTTP status is kept for the COUNTERS, not for the caller: a 401, a
     * 429 and a 503 are three different things to the rollout, and the public
     * failure is the same [TransportException] it has always been. The status
     * is read at the seam, where the server's answer is, and carried out
     * beside the failure - see [SyncHttpFailure].
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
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
        } catch (e: SyncHttpFailure) {
            // The status is the second half of the outcome: `failed` says the
            // call did not work, and the status says what the server answered
            // - and a 401, a 429 and a 503 are three different things. The
            // failure the caller sees is the one the seam built, unchanged.
            metrics.record(
                JSON_WIRE,
                operationOf(function),
                SyncTransportMetrics.outcomeOf(FAILED, e.status),
            )
            // The wrapper is unwrapped here on purpose: what the caller sees
            // is the failure the seam built, and the status was read for the
            // counters. The wrapper itself is instrumentation, and it is not
            // part of the cause chain the caller reads.
            throw transportError(
                area = "sync",
                failure = e.error.failure,
                message = e.error.message ?: "$function failed",
                cause = e.error,
                rejectedCode = REJECTED_CODE,
            )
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

    /**
     * The answer, read - and counted as it went.
     *
     * An answer this build cannot read is a `malformed` outcome: the request
     * reached the server and the server answered, but what it said is not
     * what this endpoint answers with. That is a different failure from a
     * call that never arrived, and the counters have to keep the two apart -
     * the same way the binary transport keeps them apart.
     *
     * The success counter is NOT written here: it is written by the caller,
     * after the answer was read and understood. A 2xx is not a successful sync,
     * and a counter that says otherwise is a counter the rollout cannot trust.
     */
    private suspend inline fun <T> readAnswer(
        operation: String,
        read: () -> T,
    ): T =
        try {
            read()
        } catch (e: CancellationException) {
            // A cancelled coroutine is not a malformed answer: the request
            // was abandoned, and the counter must not say the server sent
            // something unreadable.
            throw e
        } catch (e: AppError) {
            if (e.code == SyncTransportMetrics.MALFORMED_RESPONSE_CODE) {
                // The answer arrived and could not be read. An answer that
                // arrived on this wire carried `200`, and naming the status
                // is what makes this the same outcome as the binary wire's
                // unreadable answer.
                metrics.record(
                    JSON_WIRE,
                    operation,
                    SyncTransportMetrics.outcomeOf(MALFORMED, SyncHttpStatus.ANSWERED),
                )
            }
            throw e
        }

    private companion object {
        /**
         * The names this transport counts itself under.
         *
         * They are the shared vocabulary, not a copy of it: the outcome
         * names live in [SyncTransportMetrics], so that the JSON wire and the
         * binary wire cannot drift into two definitions of "success" - and
         * then two tables where the rollout reads one.
         */
        const val JSON_WIRE = SyncTransportMetrics.JSON_WIRE

        const val PUSH = SyncTransportMetrics.PUSH
        const val PULL = SyncTransportMetrics.PULL
        const val SNAPSHOT = SyncTransportMetrics.SNAPSHOT
        const val HEALTH = SyncTransportMetrics.HEALTH

        const val OK = SyncTransportMetrics.OK
        const val REJECTED = SyncTransportMetrics.REJECTED
        const val FAILED = SyncTransportMetrics.FAILED
        const val MALFORMED = SyncTransportMetrics.MALFORMED

        /**
         * The code for the class that means "something else went wrong".
         *
         * The name is the one the dashboard already groups under, and renaming
         * it would split a group that is one defect into four.
         */
        const val REJECTED_CODE = "sync.rpc_failed"
    }
}
