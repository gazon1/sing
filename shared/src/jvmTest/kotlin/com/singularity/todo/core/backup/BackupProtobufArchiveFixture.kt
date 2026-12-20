package com.singularity.todo.core.backup

import co.touchlab.kermit.CommonWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.loggerConfigInit
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.files.JvmFileSourceFactory
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.test.fakes.FakeAppDatabase
import com.singularity.todo.test.fakes.FakeReadSnapshot
import com.singularity.todo.test.fakes.FakeTasksSettingsRepository
import com.singularity.todo.test.fakes.FakeUnitOfWork
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.time.Clock

/**
 * The account, the archives and the tools the Protobuf archive tests share.
 *
 * The tests about the archive and its manifest are two classes, and both of
 * them need the same fixture: an account with one task in it, an exporter that
 * writes the archives under test, and an importer that writes into an empty
 * account. The fixture lives here so that neither test class grows into a
 * class that holds two things at once.
 */
open class BackupProtobufArchiveFixture {
    protected val tempDirLazy = lazy { Files.createTempDirectory("singularity-backup-protobuf-").toFile() }
    protected val tempDir: File by tempDirLazy

    @AfterTest
    fun tearDown() {
        if (tempDirLazy.isInitialized()) tempDir.deleteRecursively()
    }

    protected val fs = JvmFileSystem()

    protected val sourceDb = FakeAppDatabase()

    protected val targetDb = FakeAppDatabase()

    protected val owner = UserId("protobuf-archive-user")

    protected val settings = FakeTasksSettingsRepository()

    // ─── the fixture ────────────────────────────────────────────────────────────

    /** A task of the account that is exported. */
    protected fun task(id: String) =
        TaskEntity(
            id = id,
            title = "A task",
            description = null,
            projectId = null,
            dueDate = null,
            dueTime = null,
            startDate = null,
            startTime = null,
            endDate = null,
            endTime = null,
            accentColor = null,
            emoji = null,
            completedAt = null,
            archivedAt = null,
            createdAt = 1L,
            updatedAt = 1L,
            userId = owner.value,
        )

    /** The payload with one task in it. */
    protected fun payloadWithATask() =
        BackupPayload(
            schemaVersion = BackupFormat.json_schema_version,
            tasks = listOf(TaskDto(id = "task-1", title = "A task", createdAt = 1L, updatedAt = 1L)),
        )

    /** The payload as the bytes of a JSON archive. */
    protected fun jsonBytesOf(payload: BackupPayload): ByteArray =
        StableJson
            .encodeToString(BackupPayload.serializer(), payload)
            .encodeToByteArray()

    /** The exporter, writing the archives under test. */
    protected fun exporter(db: FakeAppDatabase = sourceDb) =
        BackupExporter(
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
            attachmentDao = db.attachmentDao(),
            annotationDao = db.annotationDao(),
            agendaViewDao = db.agendaViewDao(),
            chatConversationDao = db.chatConversationDao(),
            chatMessageDao = db.chatMessageDao(),
            snapshot = FakeReadSnapshot(),
            codec = JvmBackupCodec(),
            clock = Clock.System,
            fs = fs,
            cursors = BackupCursorStore(fs = fs, dir = File(tempDir, "cursor").absolutePath),
            backupDir = tempDir.absolutePath,
        )

    /** The importer, writing into the empty target database. */
    protected fun importer() =
        BackupImporter(
            log = Logger(loggerConfigInit(CommonWriter()), "backup-protobuf-archive"),
            taskDao = targetDb.taskDao(),
            noteDao = targetDb.noteDao(),
            projectDao = targetDb.projectDao(),
            tagDao = targetDb.tagDao(),
            reminderDao = targetDb.reminderDao(),
            projectReminderDao = targetDb.projectReminderDao(),
            checklistDao = targetDb.checklistDao(),
            tagGroupDao = targetDb.tagGroupDao(),
            projectTagGroupDao = targetDb.projectInheritedTagGroupDao(),
            savedSearchDao = targetDb.savedSearchDao(),
            timeEntryDao = targetDb.timeEntryDao(),
            profileDao = targetDb.profileDao(),
            agendaViewDao = targetDb.agendaViewDao(),
            attachmentDao = targetDb.attachmentDao(),
            annotationDao = targetDb.annotationDao(),
            chatConversationDao = targetDb.chatConversationDao(),
            chatMessageDao = targetDb.chatMessageDao(),
            attachmentStorage = AttachmentStorage(fs, File(tempDir, "attachments").absolutePath),
            codec = JvmBackupCodec(),
            createFileSource = JvmFileSourceFactory(),
            tasksSettings = settings,
            unitOfWork = FakeUnitOfWork(),
        )

    /** The manifest of the archive at [path]. */
    protected suspend fun manifestOf(path: String): BackupManifest =
        StableJson.decodeFromString(
            BackupManifest.serializer(),
            JvmBackupCodec()
                .import(path, fs)
                .getOrThrow()
                .manifestBytes
                .decodeToString(),
        )

    /** The payload bytes of the archive at [path]. */
    protected suspend fun payloadBytesOf(path: String): ByteArray =
        JvmBackupCodec()
            .import(path, fs)
            .getOrThrow()
            .payloadEntries.values
            .single()

    /**
     * An archive that says which encoding it is written in.
     *
     * The manifest is written by hand here, because the case under test is an
     * archive a real export would not write: an archive that lies about its
     * encoding, or that names a version nobody reads.
     */
    protected suspend fun writeArchive(
        name: String,
        payloadBytes: ByteArray,
        encoding: String,
        payloadSchemaVersion: Int,
        checksum: String = BackupDomain.sha256Hex(payloadBytes),
        shape: ManifestShape = ManifestShape(),
        entryName: String? = null,
    ): String {
        val formatVersion = shape.formatVersion ?: containerVersionOf(encoding)
        val manifest =
            """
            {"formatVersion":$formatVersion,"appName":"${shape.appName}","appVersion":"test",
            "createdAtEpochMillis":1,"userIdHash":"hash","schemaVersion":${shape.schemaVersion},
            "entityCounts":${shape.entityCounts},"payloadChecksum":"$checksum",
            "payloadEncoding":"$encoding","payloadSchemaVersion":$payloadSchemaVersion}
            """.trimIndent()
        val path = File(tempDir, name).absolutePath
        JvmBackupCodec()
            .export(
                manifest.encodeToByteArray(),
                payloadBytes,
                entryName ?: entryNameOf(formatVersion),
                emptyList(),
                path,
                fs,
            ).getOrThrow()
        return path
    }

    /**
     * An archive whose manifest is written as the bytes under test.
     *
     * The manifest is the first thing the reader reads, and the case under
     * test is a manifest that is not a manifest at all — so the bytes of it
     * are the input, not a set of fields.
     */
    protected suspend fun writeArchiveWithManifest(
        name: String,
        manifestBytes: ByteArray,
        payloadBytes: ByteArray,
    ): String {
        val path = File(tempDir, name).absolutePath
        JvmBackupCodec()
            .export(
                manifestBytes,
                payloadBytes,
                BackupFormat.ENTRY_JSON_PAYLOAD,
                emptyList(),
                path,
                fs,
            ).getOrThrow()
        return path
    }

    /**
     * The shape of the manifest of an archive the test writes by hand.
     *
     * The manifest is a thing of its own, and the fields that say which
     * application wrote it and which versions it speaks are fields of the
     * manifest — so they travel together instead of as a list of arguments
     * nobody can read in the right order.
     */
    protected data class ManifestShape(
        val formatVersion: Int? = null,
        val schemaVersion: Int = BackupFormat.json_schema_version,
        val appName: String = BackupFormat.APP_NAME,
        val entityCounts: String = ONE_TASK,
    )

    /**
     * An archive of the kind every archive was before the Protobuf payload
     * existed: its manifest names no encoding at all.
     */
    protected suspend fun writeLegacyArchive(
        name: String,
        payloadBytes: ByteArray,
        formatVersion: Int = BackupFormat.LEGACY_FORMAT_VERSION,
        schemaVersion: Int = BackupFormat.json_schema_version,
        appName: String = BackupFormat.APP_NAME,
        entityCounts: String = ONE_TASK,
    ): String {
        val manifest =
            """
            {"formatVersion":$formatVersion,"appName":"$appName","appVersion":"test",
            "createdAtEpochMillis":1,"userIdHash":"hash","schemaVersion":$schemaVersion,
            "entityCounts":$entityCounts,"payloadChecksum":"${BackupDomain.sha256Hex(payloadBytes)}"}
            """.trimIndent()
        val path = File(tempDir, name).absolutePath
        JvmBackupCodec()
            .export(
                manifest.encodeToByteArray(),
                payloadBytes,
                entryNameOf(formatVersion),
                emptyList(),
                path,
                fs,
            ).getOrThrow()
        return path
    }

    protected companion object {
        /**
         * The container version an archive of this encoding is written in.
         *
         * The same rule the writer follows: the layout follows the encoding.
         * An encoding nobody knows is written in the layout of v1 — the reader
         * refuses it on the encoding, not on the layout.
         */
        fun containerVersionOf(encoding: String): Int =
            if (encoding == BackupPayloadEncoding.PROTOBUF.wireName) {
                BackupFormat.FORMAT_VERSION
            } else {
                BackupFormat.LEGACY_FORMAT_VERSION
            }

        /** The entry the payload of a container of this version is in. */
        fun entryNameOf(formatVersion: Int): String =
            if (formatVersion == BackupFormat.LEGACY_FORMAT_VERSION) {
                BackupFormat.ENTRY_JSON_PAYLOAD
            } else {
                BackupFormat.ENTRY_PROTOBUF_PAYLOAD
            }

        /**
         * The counts of an archive that carries one task.
         *
         * The manifest counts the rows of the payload, and the restore refuses
         * an archive whose counts and rows do not agree — so a fixture that
         * says it carries no rows at all and carries a task is refused before
         * the case under test is even reached.
         */
        const val ONE_TASK = """{"tasks":1}"""
    }
}
