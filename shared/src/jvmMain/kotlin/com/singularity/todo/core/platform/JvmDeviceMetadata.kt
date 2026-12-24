package com.singularity.todo.core.platform

import com.singularity.todo.core.sync.DevicePlatform

/**
 * Device metadata for the desktop process.
 *
 * The display name comes from the host name when the environment exposes it, falling
 * back to a neutral "Desktop" label. It reads no hardware identifier and no serial
 * number.
 */
class JvmDeviceMetadata(nameOverride: String? = null, platformOverride: DevicePlatform = DevicePlatform.Desktop) :
    DeviceMetadata {
    override val platform: DevicePlatform = platformOverride

    override val deviceName: String =
        nameOverride
            ?: System.getenv("HOSTNAME")?.trim()?.takeIf { it.isNotEmpty() }
            ?: System.getenv("COMPUTERNAME")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "Desktop"
}
