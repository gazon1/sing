@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.feature.backup

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import com.singularity.todo.core.backup.BackupId
import com.singularity.todo.core.backup.BackupMetadata
import com.singularity.todo.core.backup.RemoteBackup
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.test.helpers.assertNodeDisplayed
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.awaitTagGone
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.coroutines.flow.emptyFlow
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The push dialog of the real backup screen comes back from a rebuild, and it
 * closes when the archive it names is gone.
 *
 * ## What this pins
 *
 * - A restored dialog that names an archive nobody has any more does not stay
 *   on screen asking to seal it: the person would be pushing nothing.
 * - A list that has not been read is not an answer. The dialog waits for the
 *   list rather than closing on a list nobody has looked at.
 * - The dialog that comes back is the dialog of the archive that was pushed:
 *   the payload names the archive, and the resolution reads that name.
 * - The cloud dialog comes back with the archive it names. Its payload is a
 *   snapshot of a bucket listing entry, so it restores as it was, and the
 *   restore itself is what answers a bucket object that has gone.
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
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (mounted) {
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
                }
            }
            waitForIdle()

            // A person pushes the archive: the dialog asks for the password.
            clickTag(TestTags.BACKUP_PUSH_BUTTON)
            waitForIdle()
            assertTagDisplayed(TestTags.BACKUP_PASSWORD_CONFIRM)

            // What a rotation hands to the next composition.
            val saved = registry.performSave()
            assertTrue(
                saved.isNotEmpty(),
                "the overlay holder saved nothing — it was downgraded to a plain remember",
            )

            // The composition comes back, and the dialog comes back with it:
            // the payload names the archive that was pushed.
            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            mounted = true
            waitForIdle()
            assertTagDisplayed(TestTags.BACKUP_PASSWORD_CONFIRM)

            // The archive is gone, and the archives have not been read yet.
            state = state.copy(backups = emptyList(), backupsLoaded = false)
            waitForIdle()

            // The dialog waits: the list has not been read, and the archive may
            // well be there.
            assertTagDisplayed(TestTags.BACKUP_PASSWORD_CONFIRM)

            // The list has been read and does not carry the archive. Now the
            // dialog has an answer, and it closes itself.
            state = state.copy(backupsLoaded = true)
            waitForIdle()
            awaitTagGone(TestTags.BACKUP_PASSWORD_CONFIRM)
        }

    /**
     * The cloud restore dialog comes back with the archive it names.
     *
     * The cloud payload is a snapshot of a bucket listing entry, not a
     * reference to a row of a list the screen owns: the listing is read on
     * demand, the dialog is a window of its own, and the restore itself is
     * what answers a bucket object that has gone. So the dialog restores the
     * listing entry as it was.
     *
     * This says that the payload really travels: the dialog that comes back
     * names the archive it was opened for, although the listing has not been
     * read again by then.
     */
    @Test
    fun `a restored cloud dialog comes back with the archive it names`() =
        runIsolatedComposeTest {
            var state by
                mutableStateOf(
                    BackupUiState(
                        remoteBackups = listOf(RemoteBackup(ref = "user/a.zip", name = "a.zip")),
                        remoteBackupsLoaded = true,
                    ),
                )
            var registry by
                mutableStateOf(SaveableStateRegistry(restoredValues = null, canBeSaved = { true }))
            var mounted by mutableStateOf(true)

            setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (mounted) {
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
                }
            }
            waitForIdle()

            // A person asks for the archive in the cloud to be restored: the
            // dialog asks for the password.
            clickTag(TestTags.backupRestoreFromCloud("user/a.zip"))
            waitForIdle()
            assertTagDisplayed(TestTags.BACKUP_PASSWORD_CONFIRM)

            // What a rotation hands to the next composition.
            val saved = registry.performSave()
            assertTrue(
                saved.isNotEmpty(),
                "the overlay holder saved nothing — it was downgraded to a plain remember",
            )

            // The composition comes back, and the cloud listing has not been
            // read again: it is read on demand, and the dialog is a window of
            // its own.
            mounted = false
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved, canBeSaved = { true })
            state = state.copy(remoteBackups = emptyList(), remoteBackupsLoaded = false)
            mounted = true
            waitForIdle()

            // The dialog is back, and it carries the archive it names: the
            // payload, not the listing.
            assertTagDisplayed(TestTags.BACKUP_PASSWORD_CONFIRM)
            assertNodeDisplayed(
                matcher = hasText("with the archive a.zip", substring = true),
                description = "the restored dialog names the archive it was opened for",
            )
        }
}
