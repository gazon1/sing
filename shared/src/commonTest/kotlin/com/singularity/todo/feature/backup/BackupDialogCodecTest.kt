package com.singularity.todo.feature.backup

import com.singularity.todo.core.backup.BackupId
import com.singularity.todo.core.backup.RemoteBackup
import com.singularity.todo.core.ui.components.entryFor
import com.singularity.todo.core.ui.components.envelopeOf
import com.singularity.todo.core.ui.components.overlayStateSaver
import com.singularity.todo.core.ui.components.restoreEntry
import com.singularity.todo.core.ui.components.roundTripSheet
import com.singularity.todo.core.ui.components.savedEntry
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The backup dialog's saved state carries the two things its payload-bearing
 * variants need: which backup is pushed, and which cloud archive is restored.
 */
@Tag("fast")
class BackupDialogCodecTest {
    private val saver = overlayStateSaver(BackupDialog::class, BackupDialogCodec)

    @Test
    fun `the push payload comes back intact`() {
        assertEquals(
            BackupDialog.Push(BackupId("backup-1")),
            roundTripSheet(saver, BackupDialog.Push(BackupId("backup-1"))),
        )
    }

    @Test
    fun `the cloud restore payload comes back intact`() {
        val remote =
            RemoteBackup(
                ref = "user/backup.zip",
                name = "backup.zip",
                updatedAtEpochMillis = 42L,
                sizeBytes = 7L,
            )

        assertEquals(
            BackupDialog.CloudRestore(remote),
            roundTripSheet(saver, BackupDialog.CloudRestore(remote)),
        )
    }

    @Test
    fun `the push payload is written as the backup id and nothing else`() {
        val envelope = envelopeOf(savedEntry(saver, BackupDialog.Push(BackupId("backup-1"))))

        assertEquals("backup/push", envelope.variant)
        assertEquals(setOf("backupId"), envelope.payload?.keys)
        assertEquals(
            "backup-1",
            envelope.payload
                ?.get("backupId")
                ?.jsonPrimitive
                ?.content,
        )
    }

    @Test
    fun `the cloud restore payload is written as the four fields of the archive and nothing else`() {
        val remote =
            RemoteBackup(
                ref = "user/backup.zip",
                name = "backup.zip",
                updatedAtEpochMillis = 42L,
                sizeBytes = 7L,
            )

        val envelope = envelopeOf(savedEntry(saver, BackupDialog.CloudRestore(remote)))

        assertEquals("backup/cloud-restore", envelope.variant)
        assertEquals(
            setOf("ref", "name", "updatedAtEpochMillis", "sizeBytes"),
            envelope.payload?.keys,
        )
        assertEquals(
            "user/backup.zip",
            envelope.payload
                ?.get("ref")
                ?.jsonPrimitive
                ?.content,
        )
        assertEquals(
            42L,
            envelope.payload
                ?.get("updatedAtEpochMillis")
                ?.jsonPrimitive
                ?.content
                ?.toLong(),
        )
        assertEquals(
            7L,
            envelope.payload
                ?.get("sizeBytes")
                ?.jsonPrimitive
                ?.content
                ?.toLong(),
        )
    }

    @Test
    fun `a cloud restore saved before the optional fields keeps what it must`() {
        val entry =
            entryFor(
                "backup/cloud-restore",
                buildJsonObject {
                    put("ref", "user/backup.zip")
                    put("name", "backup.zip")
                },
            )

        assertEquals(
            BackupDialog.CloudRestore(
                RemoteBackup(
                    ref = "user/backup.zip",
                    name = "backup.zip",
                ),
            ),
            restoreEntry(saver, entry),
            "an archive saved without the bucket's date and size must still come back",
        )
    }

    @Test
    fun `a cloud restore without a bucket path comes back as no sheet`() {
        val entry = entryFor("backup/cloud-restore", buildJsonObject { put("name", "backup.zip") })

        assertNull(restoreEntry(saver, entry))
    }

    @Test
    fun `a push without a backup id comes back as no sheet`() {
        val entry = entryFor("backup/push", buildJsonObject { put("name", "backup.zip") })

        assertNull(restoreEntry(saver, entry))
    }
}
