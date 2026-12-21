@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.feature.backup

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.core.backup.BackupId
import com.singularity.todo.core.backup.BackupMetadata
import com.singularity.todo.core.backup.EntityCounts
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.coroutines.flow.emptyFlow
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The restore dialog asks what to do with the rows the account already holds.
 *
 * ## What this pins
 *
 * - The choice is asked for, not assumed. An archive restored over an account
 *   that was edited since replaces the account's rows, and a person who wants
 *   to keep their own rows has to be able to say so.
 * - The archive wins when nobody says otherwise: the default is the mode the
 *   importer had before the choice existed.
 * - The mode the person picked is the mode the restore is told about. A
 *   dialog that shows a choice and drops it is worse than no dialog.
 * - What the restore did is said afterwards: what the archive carried, and
 *   what the account kept. A restore that says only "done" leaves an archive
 *   that brought nothing new looking like a restore that did not happen.
 *
 * The screen is mounted without its ViewModel: state in, events out. What is
 * under test is the screen's own question and the answer it carries.
 */
@Tag("slow")
@Tag("slow:compose")
class BackupRestoreModeUiTest {
    private val archive =
        BackupMetadata(
            id = BackupId("backup-1"),
            path = "/tmp/backup-1.zip",
            createdAtEpochMillis = 0L,
            sizeBytes = 7L,
            entityCounts = null,
        )

    @Test
    fun `the restore dialog offers both modes`() =
        runIsolatedComposeTest {
            mount(backups = listOf(archive))

            clickTag(TestTags.backupRestoreItem("backup-1"))
            waitForIdle()

            assertTagDisplayed(TestTags.BACKUP_RESTORE_MODE_REPLACE)
            assertTagDisplayed(TestTags.BACKUP_RESTORE_MODE_KEEP)
        }

    @Test
    fun `the archive wins when nobody says otherwise`() =
        runIsolatedComposeTest {
            var keepExisting: Boolean? = null
            mount(backups = listOf(archive), onRestore = { _, keep -> keepExisting = keep })

            clickTag(TestTags.backupRestoreItem("backup-1"))
            waitForIdle()
            clickTag(TestTags.BACKUP_RESTORE_MODE_CONFIRM)
            waitForIdle()

            assertEquals(
                false,
                keepExisting,
                "the default restore is the archive's win — the account's rows are replaced",
            )
        }

    @Test
    fun `the mode the person picked is the mode the restore is told about`() =
        runIsolatedComposeTest {
            var keepExisting: Boolean? = null
            mount(backups = listOf(archive), onRestore = { _, keep -> keepExisting = keep })

            clickTag(TestTags.backupRestoreItem("backup-1"))
            waitForIdle()
            clickTag(TestTags.BACKUP_RESTORE_MODE_KEEP)
            waitForIdle()
            clickTag(TestTags.BACKUP_RESTORE_MODE_CONFIRM)
            waitForIdle()

            assertEquals(
                true,
                keepExisting,
                "the mode the person picked must reach the restore, not stop at the dialog",
            )
        }

    @Test
    fun `the report says what the archive carried and what was kept`() =
        runIsolatedComposeTest {
            var state by
                mutableStateOf(
                    BackupUiState(
                        backups = listOf(archive),
                        backupsLoaded = true,
                        lastRestore =
                            RestoreReport(
                                mode = RestoreMode.KEEP_EXISTING,
                                archiveCounts = EntityCounts(tasks = 5, notes = 2, projects = 1),
                                keptCounts = EntityCounts(tasks = 3),
                                restoredAttachmentCount = 0,
                                missingAttachmentIds = emptyList(),
                            ),
                    ),
                )

            setContent {
                BackupScreen(
                    state = state,
                    events = emptyFlow(),
                    onBack = {},
                    onCreateBackup = {},
                    onSelectRestoreFile = {},
                    onRestore = { _, _ -> },
                    onDelete = {},
                    onPush = { _, _ -> },
                    onSaveToFile = {},
                    onExportSettings = {},
                    onSelectSettingsFile = {},
                    onShareSettingsJson = {},
                    onImportSettings = {},
                    onLoadRemoteBackups = {},
                    onRestoreFromCloud = { _, _, _ -> },
                    onAuthorizeScheduledBackup = {},
                )
            }
            waitForIdle()

            assertTagDisplayed(TestTags.BACKUP_RESTORE_REPORT)
            assertTextDisplayed("The archive carried 8 rows")
            assertTextDisplayed("3 rows were already yours and were left alone")
        }

    /** Mounts the screen, and records the mode a restore is told about. */
    private fun DesktopComposeUiTest.mount(
        backups: List<BackupMetadata>,
        onRestore: (String, Boolean) -> Unit = { _, _ -> },
    ) {
        var state by
            mutableStateOf(
                BackupUiState(
                    backups = backups,
                    backupsLoaded = true,
                ),
            )
        setContent {
            BackupScreen(
                state = state,
                events = emptyFlow(),
                onBack = {},
                onCreateBackup = {},
                onSelectRestoreFile = {},
                onRestore = onRestore,
                onDelete = {},
                onPush = { _, _ -> },
                onSaveToFile = {},
                onExportSettings = {},
                onSelectSettingsFile = {},
                onShareSettingsJson = {},
                onImportSettings = {},
                onLoadRemoteBackups = {},
                onRestoreFromCloud = { _, _, _ -> },
                onAuthorizeScheduledBackup = {},
            )
        }
        waitForIdle()
    }
}
