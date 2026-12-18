package com.singularity.todo.core.platform

import com.singularity.todo.core.sync.DevicePlatform

/**
 * Display identity of this installation, used by the device registry.
 *
 * [deviceName] is a human-readable label, never a hardware identifier; [platform]
 * is the stable wire platform name the registry stores alongside it.
 */
interface DeviceMetadata {
    val platform: DevicePlatform
    val deviceName: String
}
