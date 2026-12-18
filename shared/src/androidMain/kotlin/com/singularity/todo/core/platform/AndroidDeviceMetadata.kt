package com.singularity.todo.core.platform

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.singularity.todo.core.sync.DevicePlatform

/**
 * Device metadata backed by Android's system device-name setting and model name.
 *
 * The name is a label for the user, not an identifier: it prefers the user-visible
 * device name and falls back to the model. No serial, MAC, IMEI or advertising id
 * is read.
 */
class AndroidDeviceMetadata(context: Context) : DeviceMetadata {
    override val platform: DevicePlatform = DevicePlatform.Android

    override val deviceName: String =
        runCatching {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        }.getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: Build.MODEL.trim().takeIf { it.isNotEmpty() }
            ?: "Android device"
}
