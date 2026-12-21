package com.singularity.todo.core.backup

import co.touchlab.kermit.CommonWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.loggerConfigInit
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.files.JvmFileSourceFactory
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.test.fakes.FakeTasksSettingsRepository
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * A link row that two payloads of the same restore carry.
 *
 * ## What is at stake
 *
 * The link tables carry no `user_id` of their own, and their rows are whole:
 * a link between a project and a tag group is the pair, and there is nothing
 * else about it. The writers of the link tables differ, and the difference
 * matters:
 *
 * - The task's tag link and its dependency edge are written with an upsert, so
 *   a row that is written twice is written once.
 * - The project's inherited tag group was written with a plain insert. A plain
 *   insert of a row that is already there is an error, not a second row.
 *
 * So a restore whose base and whose change both carry the same link row could
 * fail on the second payload — and a restore that fails on a row it has
 * already written is a restore that says "nothing happened" about a restore
 * that did everything else.
 *
 * The keep-existing filter has a guard for this ("written in this restore"),
 * and the ordinary restore has none: the filter does not run on that path.
 */
@Tag("slow")
@Tag("slow:data")
class BackupLinkRowReentryTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()
    private lateinit var db: AppDatabase

    private val owner = UserId("link-reentry-owner")
    private val fs = JvmFileSystem()
    private val settings = FakeTasksSettingsRepository()
    private val attachmentStorage by lazy {
        AttachmentStorage(
            fs,
            File(fixture.directory(), "attachments").absolutePath,
        )
    }
    private val now = Clock.System.now().toEpochMilliseconds()

    @BeforeEach
    fun setUp() {
        db = fixture.database()
    }

    /**
     * The base and the change both carry the same link row.
     *
     * A change is a set of whole rows, and a link row is a whole row: a change
     * that repeats a link the base already carries is a change that carries it
     * again. The restore has to survive that — the link is written once, and
     * the rest of the chain lands.
     */
    @Test
    fun `a link row the base and the change both carry is written once`() =
        runTest {
            val base =
                writeArchive(
                    payloadWithTheLink(),
                    "base.zip",
                )

            val restored =
                restore(
                    base,
                    changes = listOf(payloadWithTheLink()),
                    keepExisting = false,
                )

            assertEquals(
                1,
                db.projectInheritedTagGroupDao().listAllForUser(owner.value).size,
                "the link must be there exactly once",
            )
            assertEquals(
                1,
                restored.entityCounts.projectTagGroups,
                "the archive carried one link row, and the restore says so",
            )
        }

    /**
     * The account already holds the link, and the archive carries it too.
     *
     * A restore that keeps the rows the account has must not write the link
     * again: the write would collide with the row the account has, and the
     * restore would fail over a row it was asked to leave alone.
     */
    @Test
    fun `a link row the account already holds is not written again`() =
        runTest {
            writeArchive(payloadWithTheLink(), "base.zip")
            restore(writeArchive(payloadWithTheLink(), "again.zip"), keepExisting = false)

            val restored =
                restore(
                    writeArchive(payloadWithTheLink(), "third.zip"),
                    keepExisting = true,
                )

            assertEquals(
                1,
                db.projectInheritedTagGroupDao().listAllForUser(owner.value).size,
                "the link the account holds must be there once",
            )
            assertEquals(
                1,
                restored.keptEntityCounts.projectTagGroups,
                "the link the account held must be reported as kept",
            )
        }

    /** The payload that carries the project, the tag group and the link between them. */
    private fun payloadWithTheLink(): BackupPayload =
        BackupPayload(
            schemaVersion = BackupFormat.json_schema_version,
            projects =
                listOf(
                    ProjectDto(
                        id = "project-1",
                        name = "The project",
                        color = 0,
                        createdAt = now,
                        updatedAt = now,
                    ),
                ),
            tagGroups =
                listOf(
                    TagGroupDto(
                        id = "group-1",
                        name = "The group",
                        color = 0,
                        createdAt = now,
                        updatedAt = now,
                    ),
                ),
            projectTagGroups = listOf(ProjectTagGroupDto(projectId = "project-1", tagGroupId = "group-1")),
        )

    /** The archive that carries [payload], written at [name], and its path. */
    private suspend fun writeArchive(
        payload: BackupPayload,
        name: String,
    ): String {
        val payloadBytes =
            StableJson
                .encodeToString(BackupPayload.serializer(), payload)
                .encodeToByteArray()
        val manifest =
            BackupDomain.buildManifest(
                appVersion = "test",
                nowEpochMillis = now,
                userId = owner,
                payloadBytes = payloadBytes,
                counts = BackupDomain.countsOf(payload),
                payloadEncoding = BackupPayloadEncoding.JSON,
            )
        val manifestBytes =
            StableJson
                .encodeToString(BackupManifest.serializer(), manifest)
                .encodeToByteArray()
        val path = File(fixture.directory(), name).absolutePath
        val written =
            JvmBackupCodec().export(
                manifestBytes,
                payloadBytes,
                BackupFormat.ENTRY_JSON_PAYLOAD,
                emptyList(),
                path,
                fs,
            )
        assertTrue(written.isSuccess, "the archive was not written: ${written.exceptionOrNull()}")
        return path
    }

    /** The restore under test: the archive at [path] and the changes behind it. */
    private suspend fun restore(
        path: String,
        changes: List<BackupPayload> = emptyList(),
        keepExisting: Boolean = false,
    ): RestoreResult {
        val restored =
            importer().import(
                ImportOptions(
                    sourcePath = path,
                    targetUserId = owner,
                    entries = changes.map { change(it) },
                    keepExistingRows = keepExisting,
                ),
            )
        assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")
        return restored.getOrThrow()
    }

    /** The change behind the base. */
    private fun change(payload: BackupPayload): ByteArray {
        val delta =
            BackupDelta(
                schemaVersion = BackupFormat.json_schema_version,
                cursor = now,
                payload = payload,
            )
        return StableJson.encodeToString(BackupDelta.serializer(), delta).encodeToByteArray()
    }

    /** The importer under test. */
    private fun importer() =
        BackupImporter(
            log = Logger(loggerConfigInit(CommonWriter()), "backup-link-reentry"),
            taskDao = db.taskDao(),
            noteDao = db.noteDao(),
            projectDao = db.projectDao(),
            tagDao = db.tagDao(),
            reminderDao = db.reminderDao(),
            projectReminderDao = db.projectReminderDao(),
            checklistDao = db.checklistDao(),
            tagGroupDao = db.tagGroupDao(),
            projectTagGroupDao = db.projectInheritedTagGroupDao(),
            savedSearchDao = db.savedSearchDao(),
            timeEntryDao = db.timeEntryDao(),
            profileDao = db.profileDao(),
            agendaViewDao = db.agendaViewDao(),
            attachmentDao = db.attachmentDao(),
            annotationDao = db.annotationDao(),
            chatConversationDao = db.chatConversationDao(),
            chatMessageDao = db.chatMessageDao(),
            attachmentStorage = attachmentStorage,
            codec = JvmBackupCodec(),
            createFileSource = JvmFileSourceFactory(),
            tasksSettings = settings,
            unitOfWork = RoomUnitOfWork(db),
        )
}
