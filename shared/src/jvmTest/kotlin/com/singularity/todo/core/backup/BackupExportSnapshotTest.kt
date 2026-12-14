package com.singularity.todo.core.backup

import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.test.fakes.FakeAppDatabase
import com.singularity.todo.test.fakes.FakeReadSnapshot
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The transcript is read in one snapshot.
 *
 * ## What is in here
 *
 * The two tables that hold the transcript are read in one transaction, so the
 * export cannot read them at two different moments. The account around them
 * is read in the same transaction — the archive is a picture of one moment of
 * the account (see
 * `docs/decisions/2026-12-14-the-export-reads-the-account-in-one-snapshot.md`)
 * — and this test pins the transcript's part of that: the two tables are read
 * together, inside the snapshot, and in one snapshot. What the snapshot
 * promises is spelled out in `ReadSnapshot`.
 *
 * The chat transcript is where that bites hardest, because a message hangs
 * off a conversation by a foreign key: the two tables have to be read
 * together. Read apart, the archive can miss a message that was written while
 * the export ran — a word of the account that the archive does not carry, and
 * nobody is told — and it can carry a message whose conversation it has not
 * read yet, which is an archive that cannot be restored.
 *
 * So the export reads the two tables in one snapshot, and this test says so.
 */
@Tag("fast")
class BackupExportSnapshotTest {
    private val fixtureLazy = lazy { DatabaseTestFixture.onDisk() }
    private val fixture: DatabaseTestFixture by fixtureLazy

    private val owner = UserId("export-snapshot-user")

    @AfterTest
    fun tearDown() {
        if (fixtureLazy.isInitialized()) fixture.close()
    }

    /**
     * Both chat tables are read inside the snapshot, and nowhere else.
     *
     * The fake database says whether the read that is happening is inside the
     * snapshot, so the test can tell a transcript read in one moment from a
     * transcript read in two.
     */
    @Test
    fun `the export reads the chat transcript in one snapshot`() =
        runTest {
            val db = FakeAppDatabase()
            val fs = JvmFileSystem()
            val destPath = File(fixture.directory(), "snapshot.zip").absolutePath
            val snapshot =
                FakeReadSnapshot(
                    before = { db.insideReadSnapshot = true },
                    after = { db.insideReadSnapshot = false },
                )

            val exporter =
                chatExporter(
                    db = db,
                    fs = fs,
                    directory = fixture.directory(),
                    snapshot = snapshot,
                )

            val exported =
                exporter.export(
                    exportOptions {
                        this.userId = owner
                        this.destPath = destPath
                        includeAttachments = false
                    },
                )
            assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")

            assertEquals(
                listOf("chat_messages" to true, "chat_conversations" to true),
                db.chatReads.toList(),
                "the transcript was not read in one snapshot",
            )
            // One snapshot, not one snapshot per read: the reads above would
            // look the same if the export opened a snapshot for each table.
            assertEquals(
                1,
                snapshot.opens,
                "the transcript was read in more than one snapshot",
            )
        }
}
