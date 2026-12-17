package com.singularity.todo.feature.sync.presentation

import com.singularity.todo.core.sync.LegacyClientObservation
import com.singularity.todo.core.sync.RegisteredSyncDevice
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/**
 * Device-registry slice of the sync settings screen.
 *
 * Device compatibility and activity are two separate facts from the server:
 * [RegisteredSyncDevice.needsUpdate] comes from comparing capabilities with the
 * server's current set, and [RegisteredSyncDevice.isActive] comes from the
 * server's freshness window. The UI never collapses one into the other.
 */
data class DevicesUiState(
    val devices: ImmutableList<RegisteredSyncDevice> = persistentListOf(),
    val legacyObservation: LegacyClientObservation? = null,
    val isLoading: Boolean = false,
    val isStale: Boolean = false,
    val errorMessage: String? = null,
    val pendingDeletion: RegisteredSyncDevice? = null,
    val deletingDeviceId: String? = null,
) {
    /** Active outdated devices or an active legacy-client observation. */
    val shouldWarn: Boolean
        get() = devices.any { it.isActive && it.needsUpdate } || legacyObservation != null

    val isEmpty: Boolean
        get() = devices.isEmpty() && legacyObservation == null && !isLoading && errorMessage == null
}
