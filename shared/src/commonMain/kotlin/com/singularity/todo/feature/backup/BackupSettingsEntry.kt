package com.singularity.todo.feature.backup

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.files.FilePickPurpose
import com.singularity.todo.core.files.SharePort
import com.singularity.todo.core.files.rememberAppFilePicker
import com.singularity.todo.core.files.toFilePickerResult
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings
import io.github.vinceglb.filekit.dialogs.compose.rememberFileSaverLauncher
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.backup_restore_dialog_title

/**
 * The backup feature's entry point into the Settings destination.
 *
 * The settings host composes this and nothing else of the backup feature: the
 * [BackupViewModel] and the file pickers it needs are resolved here, so the
 * backup feature owns its own screen's wiring (ADR
 * `2026-12-13-the-settings-host-composes-features-through-their-entry-points`).
 */
@Composable
fun BackupSettingsEntry(onBack: () -> Unit) {
    val backupVm: BackupViewModel = koinViewModel()
    val backupState by backupVm.stateFlow.collectAsStateWithLifecycle()

    // The restore / settings-import flows need the *path* the user picked, not just the
    // fact that they picked. `rememberAppFilePicker` hands the path straight to the
    // intent, so the launcher callback and the VM stay in step with no intermediate state.
    var pendingRestorePath by remember { mutableStateOf<String?>(null) }
    val pickBackup =
        rememberAppFilePicker(FilePickPurpose.Backup) { picked ->
            val path = picked?.path ?: return@rememberAppFilePicker
            pendingRestorePath = path
        }
    val saveBackup =
        rememberFileSaverLauncher(FileKitDialogSettings()) { file ->
            val path = file?.toFilePickerResult()?.path ?: return@rememberFileSaverLauncher
            backupVm.onIntent(BackupIntent.CreateBackupTo(path))
        }
    val pickSettings =
        rememberAppFilePicker(FilePickPurpose.SettingsJson) { picked ->
            val source = picked?.path ?: return@rememberAppFilePicker
            backupVm.onIntent(BackupIntent.ImportSettingsFrom(source))
        }
    val sharePort: SharePort = koinInject()

    BackupScreen(
        state = backupState,
        events = backupVm.events,
        onBack = onBack,
        onCreateBackup = {
            saveBackup.launch(
                // FileKit appends the extension itself; a name ending in `.zip`
                // here produced `singularity_backup_<ts>.zip.zip` on the device.
                //
                // `defaultExtension` is the name the parameter has since filekit 0.17;
                // the old `extension` one is deprecated.
                suggestedName = "singularity_backup_${System.currentTimeMillis()}",
                defaultExtension = "zip",
            )
        },
        onSelectRestoreFile = pickBackup,
        onRestore = { path, keepExisting ->
            backupVm.onIntent(BackupIntent.Restore(path, keepExisting))
        },
        onDelete = { id -> backupVm.onIntent(BackupIntent.Delete(id)) },
        onPush = { id, password -> backupVm.onIntent(BackupIntent.Push(id, password)) },
        onSaveToFile = { id -> backupVm.onIntent(BackupIntent.SaveToFile(id)) },
        onExportSettings = { backupVm.onIntent(BackupIntent.ExportSettingsSnapshot) },
        onSelectSettingsFile = pickSettings,
        onShareSettingsJson = { json ->
            // The outcome is reported, not dropped: a share the platform refused is
            // something the person who asked for it has to be told about.
            backupVm.reportShareOutcome(sharePort.shareText("Singularity settings", json))
        },
        onImportSettings = { json -> backupVm.onIntent(BackupIntent.ImportSettingsSnapshot(json)) },
        onLoadRemoteBackups = { backupVm.onIntent(BackupIntent.LoadRemoteBackups) },
        onRestoreFromCloud = { ref, password, keepExisting ->
            backupVm.onIntent(BackupIntent.RestoreFromCloud(ref, password, keepExisting))
        },
        onAuthorizeScheduledBackup = { password ->
            backupVm.onIntent(BackupIntent.AuthorizeScheduledBackup(password))
        },
    )

    pendingRestorePath?.let { path ->
        // The mode is asked for here too: a file the person picked is an
        // archive like any other, and the choice about the rows the account
        // already holds is the same choice.
        BackupRestoreModeDialog(
            title = stringResource(Res.string.backup_restore_dialog_title),
            onConfirm = { mode ->
                pendingRestorePath = null
                backupVm.onIntent(BackupIntent.Restore(path, mode.keepExistingRows))
            },
            onDismiss = { pendingRestorePath = null },
        )
    }
}
