package com.singularity.todo.core.sync

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.error.toAppError
import com.singularity.todo.core.platform.DeviceMetadata
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Registers this installation and refreshes its heartbeat from the sync cycle.
 *
 * The heartbeat travels inside [SyncEngine.syncOnce] rather than on a separate
 * launch path: one network request the cycle already owns. It is throttled for an
 * unchanged payload so a busy sync cycle does not write `last_seen_at` on every run,
 * and an unchanged payload after the interval refreshes it. A failed attempt is not
 * remembered, so the next sync cycle retries.
 */
internal class DeviceRegistrationService(
    private val deviceIdProvider: DeviceIdProvider,
    private val metadata: DeviceMetadata,
    private val api: SyncDeviceApi,
    private val appVersionName: String,
    private val clock: Clock,
    private val heartbeatInterval: Duration =
        SyncContract.DEVICE_HEARTBEAT_INTERVAL_MINUTES.minutes,
    private val capabilities: Set<DocType> = SyncContract.CURRENT_CAPABILITIES,
) {
    private val mutex = Mutex()
    private var lastSent: DeviceRegistration? = null
    private var lastSuccessAt: Long? = null

    /**
     * Sends the registration when due. Returns a failure rather than throwing; the
     * sync cycle logs it and continues with push/pull.
     */
    suspend fun registerIfDue(force: Boolean = false): Result<Unit> =
        runCatchingCancellable {
            val registration = currentRegistration()
            mutex.withLock {
                val now = clock.now().toEpochMilliseconds()
                val sentAt = lastSuccessAt
                val unchanged = lastSent == registration
                val withinInterval =
                    sentAt != null &&
                        now >= sentAt &&
                        now - sentAt < heartbeatInterval.inWholeMilliseconds
                if (!force && unchanged && withinInterval) {
                    return@withLock
                }
                api.registerDevice(registration)
                lastSent = registration
                lastSuccessAt = now
            }
        }.fold(
            onSuccess = { Result.success(Unit) },
            onFailure = { Result.failure(it.toAppError()) },
        )

    private suspend fun currentRegistration(): DeviceRegistration =
        DeviceRegistration(
            deviceId = deviceIdProvider.getOrInitStableDeviceId(),
            deviceName = metadata.deviceName.trim().takeIf { it.isNotEmpty() } ?: "Unknown device",
            platform = metadata.platform,
            appVersion = appVersionName.trim().takeIf { it.isNotEmpty() } ?: "unknown",
            protocolVersion = SyncContract.CURRENT_PROTOCOL_VERSION,
            capabilities = SyncContract.wireCapabilityKeys(capabilities).toSet(),
        )
}
