@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.feature.backup

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.core.backup.BackupId
import com.singularity.todo.core.backup.BackupMetadata
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.awaitTagGone
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.coroutines.flow.emptyFlow
import org.junit.jupiter.api.Tag
import kotlin.test.Test

/**
 * The push dialog of the real backup screen closes when the archive it names
 * is gone, and waits while the local archives have not been read yet.
 *
 * ## What this pins
 *
 * - A restored dialog that names an archive nobody has any more does not stay
 *   on screen asking to seal it: the person would be pushing nothing.
 * - A list that has not been read is not an answer. The dialog waits for the
 *   list rather than closing on a list nobody has looked at.
 *
 * The screen is mounted without its ViewModel: state in, events out. What is
 * under test is the screen's own resolution of the restored id against the
 * local archives it holds.
 */
@Tag("slow")
@Tag("slow:compose")
class BackupStaleArchiveUiTest {
    private val archive =
        BackupMetadata(
            id = BackupId("backup-1"),
            path = "/tmp/backup-1.zip",
            createdAtEpochMillis = 0L,
            sizeBytes = 7L,
            entityCounts = null,
        )

    @Test
    fun `the push dialog closes when the archive is gone`() =
        runIsolatedComposeTest {
            var state by
                mutableStateOf(
                    BackupUiState(
                        backups = listOf(archive),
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
                    onRestore = {},
                    onDelete = {},
                    onPush = { _, _ -> },
                    onSaveToFile = {},
                    onExportSettings = {},
                    onSelectSettingsFile = {},
                    onShareSettingsJson = {},
                    onImportSettings = {},
                    onLoadRemoteBackups = {},
                    onRestoreFromCloud = { _, _ -> },
                    onAuthorizeScheduledBackup = {},
                )
            }
            waitForIdle()

            // A person pushes the archive: the dialog asks for the password.
            clickTag(TestTags.BACKUP_PUSH_BUTTON)
            waitForIdle()
            assertTagDisplayed(TestTags.BACKUP_PASSWORD_CONFIRM)

            // The archives have not been read yet, so the dialog waits: the
            // archive may well be there.
            state = state.copy(backups = emptyList(), backupsLoaded = false)
            waitForIdle()
            assertTagDisplayed(TestTags.BACKUP_PASSWORD_CONFIRM)

            // The list has been read and does not carry the archive. Now the
            // dialog has an answer, and it closes itself.
            state = state.copy(backupsLoaded = true)
            waitForIdle()
            awaitTagGone(TestTags.BACKUP_PASSWORD_CONFIRM)
        }
}
