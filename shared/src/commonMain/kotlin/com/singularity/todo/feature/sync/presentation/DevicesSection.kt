package com.singularity.todo.feature.sync.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.sync.DevicePlatform
import com.singularity.todo.core.sync.RegisteredSyncDevice
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.ConfirmActionDialog
import com.singularity.todo.core.ui.components.DateLabels
import com.singularity.todo.core.ui.components.SettingsSection
import com.singularity.todo.core.ui.components.rememberDateLabels
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.devices_delete
import singularity_todo.shared.generated.resources.devices_delete_body
import singularity_todo.shared.generated.resources.devices_delete_confirm
import singularity_todo.shared.generated.resources.devices_delete_scope_hint
import singularity_todo.shared.generated.resources.devices_delete_title
import singularity_todo.shared.generated.resources.devices_empty
import singularity_todo.shared.generated.resources.devices_last_seen
import singularity_todo.shared.generated.resources.devices_legacy_notice
import singularity_todo.shared.generated.resources.devices_load_error
import singularity_todo.shared.generated.resources.devices_loading
import singularity_todo.shared.generated.resources.devices_missing_capabilities
import singularity_todo.shared.generated.resources.devices_platform_android
import singularity_todo.shared.generated.resources.devices_platform_desktop
import singularity_todo.shared.generated.resources.devices_platform_unknown
import singularity_todo.shared.generated.resources.devices_retry
import singularity_todo.shared.generated.resources.devices_section_title
import singularity_todo.shared.generated.resources.devices_stale_notice
import singularity_todo.shared.generated.resources.devices_status_inactive
import singularity_todo.shared.generated.resources.devices_status_up_to_date
import singularity_todo.shared.generated.resources.devices_status_update_required
import singularity_todo.shared.generated.resources.devices_unknown_name
import singularity_todo.shared.generated.resources.devices_unknown_version
import singularity_todo.shared.generated.resources.devices_update_warning
import kotlin.time.Instant

/**
 * Settings section listing the account's registered devices and legacy fallback.
 *
 * Stateless so tests and previews can render every status without a Koin graph or
 * a server. The section's warning is driven by the server's computed flags, and
 * the aggregate legacy observation is drawn separately from registered devices.
 */
@Composable
fun DevicesSection(
    state: DevicesUiState,
    onIntent: (SyncIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dateLabels = rememberDateLabels()

    SettingsSection(
        title = stringResource(Res.string.devices_section_title),
        modifier = modifier.testTag(TestTags.Sync.DEVICES_SECTION),
    ) {
        if (state.isLoading && state.devices.isEmpty() && state.legacyObservation == null) {
            Text(
                text = stringResource(Res.string.devices_loading),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        DevicesErrorBlock(state, onIntent)

        if (state.devices.isNotEmpty()) {
            Text(
                text = stringResource(Res.string.devices_delete_scope_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (state.shouldWarn) {
            Text(
                text = stringResource(Res.string.devices_update_warning),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag(TestTags.Sync.DEVICES_UPDATE_WARNING),
            )
        }

        state.legacyObservation?.let {
            Text(
                text = stringResource(Res.string.devices_legacy_notice),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag(TestTags.Sync.DEVICES_LEGACY_NOTICE),
            )
        }

        if (state.isEmpty) {
            Text(
                text = stringResource(Res.string.devices_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        state.devices.forEach { device ->
            DeviceRow(
                device = device,
                dateLabels = dateLabels,
                deleting = state.deletingDeviceId == device.deviceId,
                onDelete = { onIntent(SyncIntent.RequestDeviceDeletion(device.deviceId)) },
            )
        }
    }

    state.pendingDeletion?.let { pending ->
        ConfirmActionDialog(
            title = stringResource(Res.string.devices_delete_title),
            text =
                stringResource(
                    Res.string.devices_delete_body,
                    pending.deviceName.ifBlank { stringResource(Res.string.devices_unknown_name) },
                ),
            confirmButtonText = stringResource(Res.string.devices_delete_confirm),
            onConfirm = { onIntent(SyncIntent.ConfirmDeviceDeletion) },
            onDismiss = { onIntent(SyncIntent.CancelDeviceDeletion) },
        )
    }
}

@Composable
private fun DevicesErrorBlock(
    state: DevicesUiState,
    onIntent: (SyncIntent) -> Unit,
) {
    val error = state.errorMessage ?: return
    Text(
        text = error.ifBlank { stringResource(Res.string.devices_load_error) },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.testTag(TestTags.Sync.DEVICES_ERROR),
    )
    if (state.isStale) {
        Text(
            text = stringResource(Res.string.devices_stale_notice),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag(TestTags.Sync.DEVICES_STALE_NOTICE),
        )
    }
    TextButton(
        onClick = { onIntent(SyncIntent.RefreshDevices) },
        modifier = Modifier.testTag(TestTags.Sync.DEVICES_RETRY),
    ) {
        Text(stringResource(Res.string.devices_retry))
    }
}

@Composable
private fun DeviceRow(
    device: RegisteredSyncDevice,
    dateLabels: DateLabels,
    deleting: Boolean,
    onDelete: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .testTag(TestTags.Sync.deviceRow(device.deviceId))
                .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = device.deviceName.ifBlank { stringResource(Res.string.devices_unknown_name) },
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text =
                    "${platformLabel(device.platform)} · " +
                        device.appVersion.ifBlank {
                            stringResource(Res.string.devices_unknown_version)
                        },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text =
                    stringResource(
                        Res.string.devices_last_seen,
                        dateLabels.shortDateWithYear(
                            Instant
                                .fromEpochMilliseconds(device.lastSeenAt)
                                .toLocalDateTime(TimeZone.currentSystemDefault())
                                .date,
                        ),
                    ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = statusLabel(device),
                style = MaterialTheme.typography.bodySmall,
                color =
                    if (device.needsUpdate) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                modifier = Modifier.testTag(TestTags.Sync.deviceStatus(device.deviceId)),
            )
            if (device.needsUpdate && device.missingCapabilities.isNotEmpty()) {
                Text(
                    text =
                        stringResource(
                            Res.string.devices_missing_capabilities,
                            device.missingCapabilities.sorted().joinToString(", "),
                        ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        TextButton(
            onClick = onDelete,
            enabled = !deleting,
            modifier = Modifier.testTag(TestTags.Sync.deviceDelete(device.deviceId)),
        ) {
            Text(stringResource(Res.string.devices_delete))
        }
    }
}

@Composable
private fun platformLabel(platform: DevicePlatform): String =
    when (platform) {
        DevicePlatform.Android -> stringResource(Res.string.devices_platform_android)
        DevicePlatform.Desktop -> stringResource(Res.string.devices_platform_desktop)
        DevicePlatform.Unknown -> stringResource(Res.string.devices_platform_unknown)
    }

@Composable
private fun statusLabel(device: RegisteredSyncDevice): String {
    val labels =
        buildList {
            if (!device.isActive) {
                add(stringResource(Res.string.devices_status_inactive))
            } else if (!device.needsUpdate) {
                add(stringResource(Res.string.devices_status_up_to_date))
            }
            if (device.needsUpdate) {
                add(stringResource(Res.string.devices_status_update_required))
            }
        }
    return labels.joinToString(" · ")
}
