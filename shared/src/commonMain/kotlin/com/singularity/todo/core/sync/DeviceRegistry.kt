package com.singularity.todo.core.sync

import com.singularity.todo.core.error.runCatchingResult

/**
 * The platform an installation runs on, as transmitted to the device registry.
 *
 * The wire values are deliberately stable lowercase strings, not user-facing labels.
 */
enum class DevicePlatform(val wireName: String) {
    Android("android"),
    Desktop("desktop"),
    Unknown("unknown"),
    ;

    companion object {
        fun fromWire(value: String?): DevicePlatform =
            entries.firstOrNull { it.wireName == value?.lowercase() } ?: Unknown
    }
}

/**
 * What a device sends when it registers itself with the account's registry.
 *
 * The device id is the installation's stable UUID; it never changes across restarts
 * or app updates and never uses a hardware identifier. [capabilities] is the wire
 * set of document-type keys this build supports.
 */
data class DeviceRegistration(
    val deviceId: String,
    val deviceName: String,
    val platform: DevicePlatform,
    val appVersion: String,
    val protocolVersion: Int,
    val capabilities: Set<String>,
)

/**
 * One device row as the server's registry reports it.
 *
 * [needsUpdate], [missingCapabilities], [isActive] are server-computed, using the
 * server's central freshness window. The UI does not re-derive them from local
 * constants; it shows what the server knows.
 */
data class RegisteredSyncDevice(
    val deviceId: String,
    val deviceName: String,
    val platform: DevicePlatform,
    val appVersion: String,
    val protocolVersion: Int,
    val capabilities: Set<String>,
    val missingCapabilities: Set<String>,
    val needsUpdate: Boolean,
    val isActive: Boolean,
    val lastSeenAt: Long,
    val createdAt: Long,
)

/**
 * An aggregate observation of an old client that called the legacy pull RPC
 * without a device id. It is not a registered device and is never shown as one.
 */
data class LegacyClientObservation(val lastSeenAt: Long)

/**
 * The account's device registry as returned by the server.
 */
data class DeviceRegistrySnapshot(
    val devices: List<RegisteredSyncDevice>,
    val legacyObservation: LegacyClientObservation? = null,
) {
    val hasActiveOutdatedDevice: Boolean get() = devices.any { it.isActive && it.needsUpdate }

    val shouldWarn: Boolean get() = hasActiveOutdatedDevice || legacyObservation != null
}

/**
 * Device-registry operations over the sync transport.
 *
 * No method accepts an owner id: the server derives the owner from the session.
 */
interface SyncDeviceApi {
    /** Registers or refreshes the current installation and its capabilities. */
    suspend fun registerDevice(registration: DeviceRegistration)

    /** Reads the account's registered devices and aggregate legacy observation. */
    suspend fun listDevices(): DeviceRegistrySnapshot

    /** Removes one device entry owned by the account. Returns whether it existed. */
    suspend fun deleteDevice(deviceId: String): Boolean
}

/**
 * Public facade the settings UI uses for the device registry.
 *
 * A failure here is separate from the sync engine's push/pull status: the UI
 * reports it beside the device section without changing the sync state.
 */
interface DeviceRegistryRepository {
    suspend fun load(): Result<DeviceRegistrySnapshot>

    suspend fun delete(deviceId: String): Result<Unit>
}

internal class SyncDeviceRepository(private val api: SyncDeviceApi) : DeviceRegistryRepository {
    override suspend fun load(): Result<DeviceRegistrySnapshot> = runCatchingResult { api.listDevices() }

    override suspend fun delete(deviceId: String): Result<Unit> =
        runCatchingResult { api.deleteDevice(deviceId) }.map { }
}
