package com.singularity.todo.feature.backup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.backup.BackupId
import com.singularity.todo.core.backup.BackupMetadata
import com.singularity.todo.core.backup.RemoteBackup
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.ButtonSpinner
import com.singularity.todo.core.ui.components.Notification
import com.singularity.todo.core.ui.components.NotificationHost
import com.singularity.todo.core.ui.components.OverlayCodec
import com.singularity.todo.core.ui.components.OverlayEncoding
import com.singularity.todo.core.ui.components.OverlayState
import com.singularity.todo.core.ui.components.OverlayVariant
import com.singularity.todo.core.ui.components.TaggedSnackbarHost
import com.singularity.todo.core.ui.components.TopAppBar
import com.singularity.todo.core.ui.components.decodePayload
import com.singularity.todo.core.ui.components.rememberOverlayState
import com.singularity.todo.core.ui.focus.keyboardOwnedByTextEntry
import com.singularity.todo.core.ui.formatFileSize
import com.singularity.todo.core.ui.mapTestTagsAsResourceIds
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.core.ui.preview.noopClick
import com.singularity.todo.core.ui.text.SelectableText
import com.singularity.todo.core.ui.textfields.rememberSecretTextFieldState
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.datetime.TimeZone
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.action_cancel
import singularity_todo.shared.generated.resources.backup_archive_contents
import singularity_todo.shared.generated.resources.backup_authorize
import singularity_todo.shared.generated.resources.backup_authorize_text
import singularity_todo.shared.generated.resources.backup_authorize_title
import singularity_todo.shared.generated.resources.backup_back
import singularity_todo.shared.generated.resources.backup_cloud_backups
import singularity_todo.shared.generated.resources.backup_create
import singularity_todo.shared.generated.resources.backup_delete
import singularity_todo.shared.generated.resources.backup_delete_dialog_text
import singularity_todo.shared.generated.resources.backup_delete_dialog_title
import singularity_todo.shared.generated.resources.backup_device_backs_up
import singularity_todo.shared.generated.resources.backup_export_settings
import singularity_todo.shared.generated.resources.backup_import_settings
import singularity_todo.shared.generated.resources.backup_items_count
import singularity_todo.shared.generated.resources.backup_last_backup
import singularity_todo.shared.generated.resources.backup_let_device_back_up
import singularity_todo.shared.generated.resources.backup_load_cloud
import singularity_todo.shared.generated.resources.backup_local_backups
import singularity_todo.shared.generated.resources.backup_no_archives_in_cloud
import singularity_todo.shared.generated.resources.backup_none_yet
import singularity_todo.shared.generated.resources.backup_password
import singularity_todo.shared.generated.resources.backup_push
import singularity_todo.shared.generated.resources.backup_push_text
import singularity_todo.shared.generated.resources.backup_push_to_cloud
import singularity_todo.shared.generated.resources.backup_restore
import singularity_todo.shared.generated.resources.backup_restore_action
import singularity_todo.shared.generated.resources.backup_restore_dialog_title
import singularity_todo.shared.generated.resources.backup_restore_from_cloud
import singularity_todo.shared.generated.resources.backup_restore_from_cloud_text
import singularity_todo.shared.generated.resources.backup_restore_mode_keep
import singularity_todo.shared.generated.resources.backup_restore_mode_keep_text
import singularity_todo.shared.generated.resources.backup_restore_mode_replace
import singularity_todo.shared.generated.resources.backup_restore_mode_replace_text
import singularity_todo.shared.generated.resources.backup_restore_report_attachments
import singularity_todo.shared.generated.resources.backup_restore_report_carried
import singularity_todo.shared.generated.resources.backup_restore_report_kept
import singularity_todo.shared.generated.resources.backup_restore_report_missing_attachments
import singularity_todo.shared.generated.resources.backup_restore_report_title
import singularity_todo.shared.generated.resources.backup_restore_update_app
import singularity_todo.shared.generated.resources.backup_save_to_file
import singularity_todo.shared.generated.resources.backup_settings_ready
import singularity_todo.shared.generated.resources.backup_share
import singularity_todo.shared.generated.resources.backup_title
import singularity_todo.shared.generated.resources.backup_working

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupScreen(
    state: BackupUiState,
    events: Flow<BackupUiEvent>,
    onBack: () -> Unit,
    onCreateBackup: () -> Unit,
    /** Called when user wants to restore — platform shell should open file picker and call [onRestore]. */
    onSelectRestoreFile: () -> Unit,
    /**
     * Called when the person restored an archive.
     *
     * [keepExistingRows] is the mode they chose in the restore dialog: false,
     * the archive wins; true, the rows the account already holds are left
     * alone and only the missing ones are added.
     */
    onRestore: (sourcePath: String, keepExistingRows: Boolean) -> Unit,
    onDelete: (BackupId) -> Unit,
    /**
     * Called when the user wants to upload a backup to the cloud.
     *
     * [password] is the key the archive is sealed with. It is asked for at the
     * moment of the push, handed over once, and kept nowhere.
     */
    onPush: (BackupId, CharArray) -> Unit,
    /**
     * Called when the user wants a copy of the backup outside the app.
     *
     * The platform shell hands the archive to the system share sheet, which is
     * where "Save to Files" and every cloud-storage app live.
     */
    onSaveToFile: (BackupId) -> Unit,
    /** Called when user wants to export settings as a JSON snapshot for sharing. */
    onExportSettings: () -> Unit,
    /**
     * Called when user wants to import settings from a JSON file.
     * Platform shell should open a file picker and call this with the file content.
     */
    onSelectSettingsFile: () -> Unit,
    /**
     * Called after [onExportSettings] with the settings JSON.
     * Platform shell should present the JSON to the user via system share sheet.
     * (Also called automatically when user taps the "Share settings" snackbar action.)
     */
    onShareSettingsJson: (json: String) -> Unit,
    /**
     * Called when user has selected a settings JSON file from [onSelectSettingsFile].
     * [jsonContent] is the raw content of the selected JSON file.
     */
    onImportSettings: (jsonContent: String) -> Unit,
    /** Called when the user wants to see the archives that live in the cloud. */
    onLoadRemoteBackups: () -> Unit,
    /**
     * Called when the user picks an archive in the cloud.
     *
     * [remoteRef] is the archive's path in the bucket — the repository downloads it
     * into the app's own backup directory and imports it from there.
     *
     * [password] is the key the archive was sealed with. The archive in the bucket
     * is ciphertext, and the person who pushed it is the one who can open it.
     */
    onRestoreFromCloud: (remoteRef: String, password: CharArray, keepExistingRows: Boolean) -> Unit,
    /**
     * Called when the user wants this device to push backups on its own.
     *
     * [password] wraps the device key — it is asked **once**, and it does not
     * stay on the device. The person who restores an archive still needs it.
     */
    onAuthorizeScheduledBackup: (CharArray) -> Unit,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val overlay = rememberOverlayState<BackupDialog>(codec = BackupDialogCodec)

    // The screen owns the single collection of the event bus. The bus is a
    // channel, and a channel has one consumer: a second collector on `events`
    // takes its share of the events away from this one. That is how every
    // error used to land in a collector that dropped it — the export failed and
    // the screen said nothing. The mapped notifications travel to the host over
    // a channel of their own, so the host is the only consumer of those.
    val notificationChannel = remember { Channel<Notification>(Channel.BUFFERED) }
    val notificationFlow = remember(notificationChannel) { notificationChannel.receiveAsFlow() }

    // The snackbar's own copy is resolved here, outside the effect: the effect
    // runs in a coroutine, not in a composition, so it cannot ask for a
    // resource of its own.
    val settingsReadyMessage = stringResource(Res.string.backup_settings_ready)
    val shareLabel = stringResource(Res.string.backup_share)
    val updateAppMessage = stringResource(Res.string.backup_restore_update_app)

    // Collect SettingsSnapshotExported events and show a snackbar with share action.
    LaunchedEffect(events) {
        events.collect { event ->
            when (event) {
                is BackupUiEvent.SettingsSnapshotExported -> {
                    val launched =
                        snackbarHostState.showSnackbar(
                            message = settingsReadyMessage,
                            actionLabel = shareLabel,
                        )
                    // If user tapped "Share", trigger share.
                    if (launched == SnackbarResult.ActionPerformed) {
                        onShareSettingsJson(event.json)
                    }
                }

                is BackupUiEvent.ShowSnackbar -> {
                    snackbarHostState.showSnackbar(event.message)
                }

                is BackupUiEvent.Error -> {
                    val message =
                        if (event.code?.let(::requiresBackupAppUpdate) ==
                            true
                        ) {
                            updateAppMessage
                        } else {
                            event.message
                        }
                    notificationChannel.send(Notification.Error(message))
                }
            }
        }
    }

    NotificationHost(events = notificationFlow)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.backup_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag(TestTags.BACKUP_TOP_BAR_BACK)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.backup_back))
                    }
                },
            )
        },
        // The tagged host: the snackbar's message is the translator's, and a
        // flow that waits for "Backup created" waits forever on a Russian
        // device. The tag says a snackbar was shown without saying what it
        // said.
        snackbarHost = { TaggedSnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp),
        ) {
            // Action buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onCreateBackup,
                    modifier = Modifier.weight(1f).testTag(TestTags.BACKUP_CREATE_BUTTON),
                    enabled = !state.isWorking,
                ) {
                    Text(stringResource(Res.string.backup_create))
                }
                Button(
                    onClick = onSelectRestoreFile,
                    modifier = Modifier.weight(1f).testTag(TestTags.BACKUP_RESTORE_BUTTON),
                    enabled = !state.isWorking,
                ) {
                    Text(stringResource(Res.string.backup_restore))
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // What the archive carries, and what it does not.
            //
            // Two kinds of rows stay out of it — the pending AI suggestions and
            // the staged calendar imports — and both are things the user can
            // see in the app. The archive has to say so where the archive is
            // made, not only in a document nobody reads.
            //
            // The list of what it carries is not exhaustive: the archive holds
            // the account's content, and the inventory in
            // `docs/architecture/backup.md` is what says exactly what that is.
            // A list that named some of the kinds and not the others would be
            // read as the whole of it, so the sentence says what the archive
            // is and leaves the rows to the document.
            Text(
                stringResource(Res.string.backup_archive_contents),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(8.dp))

            // Settings snapshot buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onExportSettings,
                    modifier = Modifier.weight(1f).testTag(TestTags.BACKUP_EXPORT_SETTINGS),
                    enabled = !state.isWorking,
                ) {
                    Text(stringResource(Res.string.backup_export_settings))
                }
                OutlinedButton(
                    onClick = onSelectSettingsFile,
                    modifier = Modifier.weight(1f).testTag(TestTags.BACKUP_IMPORT_SETTINGS),
                    enabled = !state.isWorking,
                ) {
                    Text(stringResource(Res.string.backup_import_settings))
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Working indicator
            if (state.isWorking) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ButtonSpinner()
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(Res.string.backup_working), style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(modifier = Modifier.height(16.dp))
            }

            // Last backup summary
            state.lastBackup?.let { summary ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors =
                        CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                        ),
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            stringResource(Res.string.backup_last_backup),
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Text(formatFileSize(summary.byteSize), style = MaterialTheme.typography.bodyMedium)
                        Text(
                            stringResource(Res.string.backup_items_count, summary.entityCount),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }

            // What the last restore did. A restore that says only "done"
            // leaves two outcomes looking the same: an archive that brought
            // nothing new, and a restore that did not happen.
            state.lastRestore?.let { report ->
                RestoreReportCard(report)
                Spacer(modifier = Modifier.height(16.dp))
            }

            // Backup list
            Text(
                stringResource(Res.string.backup_local_backups),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 8.dp),
            )

            if (state.backups.isEmpty()) {
                Text(
                    stringResource(Res.string.backup_none_yet),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.backups, key = { it.id.value }) { backup ->
                        BackupListItem(
                            backup = backup,
                            onRestore = { keepExisting -> onRestore(backup.path, keepExisting) },
                            onPush = { overlay.show(BackupDialog.Push(backup.id)) },
                            onSaveToFile = { onSaveToFile(backup.id) },
                            onDelete = { onDelete(backup.id) },
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // The other half of the push. A backup that was uploaded and can never be
            // fetched is a feature that stops at the button: the person has no way back
            // to their own archive, and nothing on the screen says why.
            Text(
                stringResource(Res.string.backup_cloud_backups),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 8.dp),
            )

            // A backup on this device dies with this device. The daily run can put one
            // in the cloud without a person — but only when the device holds a key of
            // its own, and getting that key needs the password exactly once.
            if (state.scheduledBackupAuthorized) {
                Text(
                    stringResource(Res.string.backup_device_backs_up),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                OutlinedButton(
                    onClick = { overlay.show(BackupDialog.Authorize) },
                    modifier = Modifier.testTag(TestTags.BACKUP_AUTHORIZE_SCHEDULED_BUTTON),
                    enabled = !state.isWorking,
                ) {
                    Text(stringResource(Res.string.backup_let_device_back_up))
                }
            }

            if (!state.remoteBackupsLoaded) {
                OutlinedButton(
                    onClick = onLoadRemoteBackups,
                    modifier = Modifier.testTag(TestTags.BACKUP_LOAD_REMOTE_BUTTON),
                    enabled = !state.isWorking,
                ) {
                    Text(stringResource(Res.string.backup_load_cloud))
                }
            } else if (state.remoteBackups.isEmpty()) {
                Text(
                    stringResource(Res.string.backup_no_archives_in_cloud),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.remoteBackups.forEach { remote ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                SelectableText(
                                    text = remote.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                // The bucket knows when the archive was written and how
                                // big it is, and a list of bare names makes the person
                                // guess which archive they are looking at.
                                remote.updatedAtEpochMillis?.let { written ->
                                    Text(
                                        text = formatDate(written),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                remote.sizeBytes?.let { size ->
                                    Text(
                                        text = formatFileSize(size),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            OutlinedButton(
                                onClick = { overlay.show(BackupDialog.CloudRestore(remote)) },
                                modifier =
                                    Modifier.testTag(
                                        TestTags.backupRestoreFromCloud(remote.ref),
                                    ),
                                enabled = !state.isWorking,
                            ) {
                                Text(stringResource(Res.string.backup_restore_action))
                            }
                        }
                    }
                }
            }
        }
    }

    CloseWhenTheArchiveIsGone(overlay = overlay, state = state)

    when (val dialog = overlay.sheet) {
        is BackupDialog.Push -> {
            BackupPasswordDialog(
                title = stringResource(Res.string.backup_push_to_cloud),
                text = stringResource(Res.string.backup_push_text),
                confirmLabel = stringResource(Res.string.backup_push),
                onConfirm = { password ->
                    overlay.dismissSheet()
                    onPush(dialog.backupId, password)
                },
                onDismiss = { overlay.dismissSheet() },
            )
        }

        is BackupDialog.CloudRestore -> {
            // The mode is a question of the restore, and the cloud restore is
            // a restore: the same choice, asked in the same words.
            var mode by remember { mutableStateOf(RestoreMode.DEFAULT) }
            BackupPasswordDialog(
                title = stringResource(Res.string.backup_restore_from_cloud),
                text = stringResource(Res.string.backup_restore_from_cloud_text, dialog.remote.name),
                confirmLabel = stringResource(Res.string.backup_restore_action),
                extraContent = { BackupRestoreModeChoices(mode) { mode = it } },
                onConfirm = { password ->
                    overlay.dismissSheet()
                    onRestoreFromCloud(dialog.remote.ref, password, mode.keepExistingRows)
                },
                onDismiss = { overlay.dismissSheet() },
            )
        }

        is BackupDialog.Authorize -> {
            BackupPasswordDialog(
                title = stringResource(Res.string.backup_authorize_title),
                // The honest sentence about what the password does: it wraps the key
                // this device uses from now on. The archives that are already in the
                // cloud carry the password they were made with, and saying so here
                // is better than letting the person find out at a restore.
                text = stringResource(Res.string.backup_authorize_text),
                confirmLabel = stringResource(Res.string.backup_authorize),
                onConfirm = { password ->
                    overlay.dismissSheet()
                    onAuthorizeScheduledBackup(password)
                },
                onDismiss = { overlay.dismissSheet() },
            )
        }

        null -> {
            Unit
        }
    }
}

/**
 * The dialog that asks what a restore should do with the rows the account
 * already holds.
 *
 * The two modes are named in words, because the difference between them is
 * not a detail of the implementation: one replaces the account's rows with the
 * archive's, the other leaves them alone and adds only what is missing. A
 * person who does not know which one they are pressing cannot choose.
 *
 * The mode the person picks travels with the restore, and the report that
 * comes back says how many rows were kept.
 */
@Composable
internal fun BackupRestoreModeDialog(
    title: String,
    onConfirm: (RestoreMode) -> Unit,
    onDismiss: () -> Unit,
) {
    var mode by remember { mutableStateOf(RestoreMode.DEFAULT) }
    AlertDialog(
        onDismissRequest = onDismiss,
        // A dialog is its own window on Android, so the app-root
        // testTagsAsResourceId never reaches it. Without this the tags on the
        // choices and the button are invisible to Maestro.
        modifier = Modifier.mapTestTagsAsResourceIds(),
        title = { Text(title) },
        text = { BackupRestoreModeChoices(mode) { mode = it } },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(mode) },
                modifier =
                    Modifier
                        .testTag(TestTags.BACKUP_RESTORE_MODE_CONFIRM)
                        .mapTestTagsAsResourceIds(),
            ) {
                Text(stringResource(Res.string.backup_restore_action))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(Res.string.action_cancel))
            }
        },
    )
}

/**
 * The two modes, and what the chosen one does.
 *
 * The explanation sits under the choices and follows the choice: the person
 * reads what the mode they picked does, not what the other one does.
 */
@Composable
internal fun BackupRestoreModeChoices(
    selected: RestoreMode,
    onSelect: (RestoreMode) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        BackupRestoreModeChoice(
            label = stringResource(Res.string.backup_restore_mode_replace),
            selected = selected == RestoreMode.ARCHIVE_WINS,
            tag = TestTags.BACKUP_RESTORE_MODE_REPLACE,
            onSelect = { onSelect(RestoreMode.ARCHIVE_WINS) },
        )
        BackupRestoreModeChoice(
            label = stringResource(Res.string.backup_restore_mode_keep),
            selected = selected == RestoreMode.KEEP_EXISTING,
            tag = TestTags.BACKUP_RESTORE_MODE_KEEP,
            onSelect = { onSelect(RestoreMode.KEEP_EXISTING) },
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text =
                stringResource(
                    when (selected) {
                        RestoreMode.ARCHIVE_WINS -> Res.string.backup_restore_mode_replace_text
                        RestoreMode.KEEP_EXISTING -> Res.string.backup_restore_mode_keep_text
                    },
                ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** One mode: the radio button and the name of the mode. */
@Composable
private fun BackupRestoreModeChoice(
    label: String,
    selected: Boolean,
    tag: String,
    onSelect: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                // The whole line is the choice, not only the dot: a person
                // taps the words they read, and a control that only answers
                // to a small circle is a control that answers to the wrong
                // thing.
                .selectable(
                    selected = selected,
                    onClick = onSelect,
                    role = Role.RadioButton,
                ).testTag(tag)
                .mapTestTagsAsResourceIds(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * What the last restore did, in numbers.
 *
 * The counts are the ones the restore produced: what the archive carried, what
 * was kept, and what happened to the attachments. Nothing is derived from
 * them, because a derived number is one that can be wrong.
 */
@Composable
private fun RestoreReportCard(report: RestoreReport) {
    Card(
        modifier =
            Modifier
                .fillMaxWidth()
                .testTag(TestTags.BACKUP_RESTORE_REPORT),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
            ),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                stringResource(Res.string.backup_restore_report_title),
                style = MaterialTheme.typography.labelMedium,
            )
            Text(
                stringResource(Res.string.backup_restore_report_carried, report.carriedRows),
                style = MaterialTheme.typography.bodyMedium,
            )
            if (report.keptAnything) {
                Text(
                    stringResource(Res.string.backup_restore_report_kept, report.keptRows),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (report.restoredAttachmentCount > 0) {
                Text(
                    stringResource(Res.string.backup_restore_report_attachments, report.restoredAttachmentCount),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (report.missingAttachments > 0) {
                Text(
                    stringResource(Res.string.backup_restore_report_missing_attachments, report.missingAttachments),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
fun BackupListItem(
    backup: BackupMetadata,
    onRestore: (keepExistingRows: Boolean) -> Unit,
    onPush: () -> Unit,
    onSaveToFile: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showRestoreConfirm by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    Card(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                SelectableText(
                    text = backup.id.value,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = formatDate(backup.createdAtEpochMillis),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = formatFileSize(backup.sizeBytes),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            BackupListActions(
                restoreTag = TestTags.backupRestoreItem(backup.id.value),
                onRestore = { showRestoreConfirm = true },
                onPush = onPush,
                onSaveToFile = onSaveToFile,
                onDelete = { showDeleteConfirm = true },
            )
        }
    }

    if (showRestoreConfirm) {
        // The mode is asked for, not assumed: an archive restored over an
        // account that was edited since replaces the account's rows, and a
        // person who wants to keep their own rows has to be able to say so.
        BackupRestoreModeDialog(
            title = stringResource(Res.string.backup_restore_dialog_title),
            onConfirm = { mode ->
                showRestoreConfirm = false
                onRestore(mode.keepExistingRows)
            },
            onDismiss = { showRestoreConfirm = false },
        )
    }

    if (showDeleteConfirm) {
        BackupConfirmDialog(
            title = stringResource(Res.string.backup_delete_dialog_title),
            text = stringResource(Res.string.backup_delete_dialog_text),
            confirmLabel = stringResource(Res.string.backup_delete),
            confirmColor = MaterialTheme.colorScheme.error,
            onConfirm = {
                showDeleteConfirm = false
                onDelete()
            },
            onDismiss = { showDeleteConfirm = false },
        )
    }
}

/**
 * The four actions one archive offers.
 *
 * Four buttons and four names: the icons are affordances, and each of them says
 * in words what it does, in the language the screen is drawn in.
 */
@Composable
private fun BackupListActions(
    restoreTag: String,
    onRestore: () -> Unit,
    onPush: () -> Unit,
    onSaveToFile: () -> Unit,
    onDelete: () -> Unit,
) {
    IconButton(
        onClick = onRestore,
        modifier = Modifier.testTag(restoreTag),
    ) {
        Icon(
            Icons.Default.Restore,
            stringResource(Res.string.backup_restore_action),
            tint = MaterialTheme.colorScheme.primary,
        )
    }
    IconButton(
        onClick = onPush,
        modifier = Modifier.testTag(TestTags.BACKUP_PUSH_BUTTON),
    ) {
        Icon(
            Icons.Default.CloudUpload,
            stringResource(Res.string.backup_push_to_cloud),
            tint = MaterialTheme.colorScheme.primary,
        )
    }
    IconButton(onClick = onSaveToFile) {
        Icon(
            Icons.Default.SaveAlt,
            stringResource(Res.string.backup_save_to_file),
            tint = MaterialTheme.colorScheme.primary,
        )
    }
    IconButton(onClick = onDelete) {
        Icon(
            Icons.Default.Delete,
            stringResource(Res.string.backup_delete),
            tint = MaterialTheme.colorScheme.error,
        )
    }
}

/**
 * Closes a push dialog that names an archive that is gone.
 *
 * The person would be asked to seal an archive that is not there. A list that
 * has not been read yet is not an answer, so the dialog waits for it rather
 * than closing on a list nobody has looked at.
 */
@Composable
private fun CloseWhenTheArchiveIsGone(
    overlay: OverlayState<BackupDialog>,
    state: BackupUiState,
) {
    val pushDialog = overlay.sheet as? BackupDialog.Push
    LaunchedEffect(pushDialog, state.backupsLoaded, state.backups) {
        if (pushDialog != null &&
            state.backupsLoaded &&
            state.backups.none { it.id == pushDialog.backupId }
        ) {
            overlay.dismissSheet()
        }
    }
}

/**
 * The "are you sure" dialog both destructive actions ask with.
 *
 * One dialog, not two: the two actions differ in wording and in the colour of the
 * button that carries them out, and nothing else. Two copies of the same dialog
 * are two places for the dismiss behaviour to drift apart.
 */
@Composable
private fun BackupConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmColor: Color = MaterialTheme.colorScheme.primary,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(confirmLabel, color = confirmColor)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(Res.string.action_cancel))
            }
        },
    )
}

/**
 * The dialog that asks for the password the cloud archive is sealed with.
 *
 * One dialog serves both directions — the push and the restore — because the
 * question is the same one and the answer is the same secret: the archive in the
 * bucket is ciphertext, and the key is the person's password.
 *
 * ## The password is not kept
 *
 * The field is a *local* one: the text belongs to the field, and to nobody else.
 * The password is handed over as a `CharArray` and goes straight to the repository,
 * which wipes it. It is not written to the state, not to the settings and not to
 * the keychain — a forgotten password means a lost archive, and that is the honest
 * price of a key the server never has.
 *
 * "Not written to the state" includes the saved-instance-state bundle: the field's
 * state is a plain [remember], not a saveable one, so a rotation brings the dialog
 * back and asks for the password again. A password in that bundle is a password on
 * disk, and the bundle outlives the process.
 *
 * What the runtime keeps is the field's own text, for as long as the field lives,
 * and the immutable copy Compose makes of it. A secret in memory cannot be made to
 * vanish on demand — it can only stop being reachable — and what this feature
 * promises is the second thing: the password is not *kept*, and the copy that
 * travels is wiped.
 */
@Composable
private fun BackupPasswordDialog(
    title: String,
    text: String,
    confirmLabel: String,
    onConfirm: (CharArray) -> Unit,
    onDismiss: () -> Unit,
    /** What the dialog asks besides the password: the restore mode, for the cloud restore. */
    extraContent: (@Composable () -> Unit)? = null,
) {
    val passwordState = rememberSecretTextFieldState()
    AlertDialog(
        onDismissRequest = onDismiss,
        // A dialog is its own Android window, so the app-root
        // testTagsAsResourceId never reaches it. Without this the tags on the
        // field and the button are invisible to Maestro.
        modifier = Modifier.mapTestTagsAsResourceIds(),
        title = { Text(title) },
        text = {
            Column {
                Text(text, style = MaterialTheme.typography.bodyMedium)
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedSecureTextField(
                    state = passwordState,
                    label = { Text(stringResource(Res.string.backup_password)) },
                    textObfuscationMode = TextObfuscationMode.Hidden,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            // A field being typed into owns the keyboard: the
                            // app-wide shortcuts stand down while the caret is in it.
                            .keyboardOwnedByTextEntry()
                            .testTag(TestTags.BACKUP_PASSWORD_FIELD)
                            .mapTestTagsAsResourceIds(),
                )
                extraContent?.invoke()
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(passwordState.text.toString().toCharArray()) },
                enabled = passwordState.text.isNotBlank(),
                modifier =
                    Modifier
                        .testTag(TestTags.BACKUP_PASSWORD_CONFIRM)
                        .mapTestTagsAsResourceIds(),
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(Res.string.action_cancel))
            }
        },
    )
}

internal sealed interface BackupDialog {
    data class Push(val backupId: BackupId) : BackupDialog

    data class CloudRestore(val remote: RemoteBackup) : BackupDialog

    data object Authorize : BackupDialog
}

/**
 * The saved-state contract of [BackupDialog]'s payload-bearing variants.
 *
 * Both payloads are bounded: a backup id, and the four fields of the cloud
 * listing entry the restore dialog reads. The bucket path is a path and not a
 * credential — the bucket's own keys never leave the device.
 */
internal object BackupDialogCodec : OverlayCodec<BackupDialog> {
    override fun encode(sheet: BackupDialog): OverlayEncoding =
        when (sheet) {
            is BackupDialog.Push -> {
                OverlayEncoding.Payload(
                    OverlayVariant(
                        id = "backup/push",
                        payload =
                            StableJson
                                .encodeToJsonElement(
                                    BackupPushPayload.serializer(),
                                    BackupPushPayload(sheet.backupId.value),
                                ).jsonObject,
                    ),
                )
            }

            is BackupDialog.CloudRestore -> {
                OverlayEncoding.Payload(
                    OverlayVariant(
                        id = "backup/cloud-restore",
                        payload =
                            StableJson
                                .encodeToJsonElement(
                                    CloudRestorePayload.serializer(),
                                    CloudRestorePayload(
                                        ref = sheet.remote.ref,
                                        name = sheet.remote.name,
                                        updatedAtEpochMillis = sheet.remote.updatedAtEpochMillis,
                                        sizeBytes = sheet.remote.sizeBytes,
                                    ),
                                ).jsonObject,
                    ),
                )
            }

            BackupDialog.Authorize -> {
                OverlayEncoding.ClassName
            }
        }

    override fun decode(
        variantId: String,
        payload: JsonObject?,
    ): BackupDialog? =
        when (variantId) {
            "backup/push" -> {
                decodePayload(payload, BackupPushPayload.serializer())?.let { BackupDialog.Push(BackupId(it.backupId)) }
            }

            "backup/cloud-restore" -> {
                decodePayload(payload, CloudRestorePayload.serializer())?.let {
                    BackupDialog.CloudRestore(
                        RemoteBackup(
                            ref = it.ref,
                            name = it.name,
                            updatedAtEpochMillis = it.updatedAtEpochMillis,
                            sizeBytes = it.sizeBytes,
                        ),
                    )
                }
            }

            else -> {
                null
            }
        }
}

@Serializable
private data class BackupPushPayload(val backupId: String)

@Serializable
private data class CloudRestorePayload(
    val ref: String,
    val name: String,
    val updatedAtEpochMillis: Long? = null,
    val sizeBytes: Long? = null,
)

private fun formatDate(epochMillis: Long): String = formatBackupDate(epochMillis, TimeZone.currentSystemDefault())
// ===== Preview =====

@Composable
private fun BackupScreenContentPreview(state: BackupUiState) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.backup_title)) },
                navigationIcon = {
                    IconButton(onClick = noopClick) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.backup_back))
                    }
                },
            )
        },
        snackbarHost = { TaggedSnackbarHost(SnackbarHostState()) },
    ) { padding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = noopClick,
                    modifier = Modifier.weight(1f),
                    enabled = !state.isWorking,
                ) {
                    Text(stringResource(Res.string.backup_create))
                }
                Button(
                    onClick = noopClick,
                    modifier = Modifier.weight(1f),
                    enabled = !state.isWorking,
                ) {
                    Text(stringResource(Res.string.backup_restore))
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // What the archive carries, and what it does not — see the note on
            // the phone's screen above.
            Text(
                stringResource(Res.string.backup_archive_contents),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(16.dp))

            if (state.isWorking) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ButtonSpinner()
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(Res.string.backup_working), style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(modifier = Modifier.height(16.dp))
            }

            state.lastBackup?.let { summary ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors =
                        CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                        ),
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            stringResource(Res.string.backup_last_backup),
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Text(formatFileSize(summary.byteSize), style = MaterialTheme.typography.bodyMedium)
                        Text(
                            stringResource(Res.string.backup_items_count, summary.entityCount),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }

            Text(
                stringResource(Res.string.backup_local_backups),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 8.dp),
            )

            if (state.backups.isEmpty()) {
                Text(
                    stringResource(Res.string.backup_none_yet),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.backups, key = { it.id.value }) { backup ->
                        BackupListItem(
                            backup = backup,
                            onRestore = { noopClick() },
                            onPush = noopClick,
                            onSaveToFile = noopClick,
                            onDelete = noopClick,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun BackupScreenContentPreview() =
    PreviewThemed(darkTheme = false, useSurface = false) {
        BackupScreenContentPreview(
            state =
                BackupUiState(
                    isWorking = false,
                    backups =
                        listOf(
                            BackupMetadata(
                                id = BackupId("backup_2026-09-05_14-30-00.zip"),
                                path = "/backups/backup_2026-09-05_14-30-00.zip",
                                createdAtEpochMillis = System.currentTimeMillis() - 86400000,
                                sizeBytes = 1_234_567,
                                entityCounts =
                                    com.singularity.todo.core.backup.EntityCounts(
                                        tasks = 10,
                                        notes = 5,
                                        projects = 3,
                                    ),
                            ),
                            BackupMetadata(
                                id = BackupId("backup_2026-09-04_10-15-00.zip"),
                                path = "/backups/backup_2026-09-04_10-15-00.zip",
                                createdAtEpochMillis = System.currentTimeMillis() - 172800000,
                                sizeBytes = 2_345_678,
                                entityCounts =
                                    com.singularity.todo.core.backup.EntityCounts(
                                        tasks = 15,
                                        notes = 8,
                                        projects = 4,
                                    ),
                            ),
                        ),
                    lastBackup =
                        BackupSummary(
                            destPath = "/backups/backup_2026-09-05_14-30-00.zip",
                            byteSize = 1_234_567,
                            entityCount = 18,
                        ),
                ),
        )
    }

@OptIn(ExperimentalMaterial3Api::class)
@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun BackupScreenEmptyPreview() =
    PreviewThemed(darkTheme = false, useSurface = false) {
        BackupScreenContentPreview(
            state =
                BackupUiState(
                    isWorking = false,
                    backups = emptyList(),
                    lastBackup = null,
                ),
        )
    }

@OptIn(ExperimentalMaterial3Api::class)
@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun BackupScreenWorkingPreview() =
    PreviewThemed(darkTheme = false, useSurface = false) {
        BackupScreenContentPreview(
            state =
                BackupUiState(
                    isWorking = true,
                    backups = emptyList(),
                    lastBackup = null,
                ),
        )
    }
