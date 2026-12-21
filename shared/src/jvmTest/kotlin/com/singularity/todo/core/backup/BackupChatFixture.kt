package com.singularity.todo.core.backup

import co.touchlab.kermit.CommonWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.loggerConfigInit
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.ReadSnapshot
import com.singularity.todo.core.database.RoomReadSnapshot
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.core.files.JvmFileSourceFactory
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.feature.ai.chat.data.ChatConversationDao
import com.singularity.todo.feature.ai.chat.data.ChatConversationEntity
import com.singularity.todo.feature.ai.chat.data.ChatMessageDao
import com.singularity.todo.feature.ai.chat.data.ChatMessageEntity
import com.singularity.todo.feature.ai.chat.persistence.ChatMessageStatus
import com.singularity.todo.feature.ai.chat.persistence.PersistedChatRole
import com.singularity.todo.test.fakes.FakeTasksSettingsRepository
import java.io.File
import kotlin.time.Clock

/**
 * The exporter that reads a database — the first of the harness the chat
 * archive tests share.
 *
 * ## What is in here
 *
 * The importer that writes one, the rows of one conversation, and the
 * writer of an archive whose payload the test made up.
 *
 * The last of them earns its place: an archive that is written by hand can
 * carry a role this build does not know, or a message whose id belongs to
 * another profile — the cases a real export cannot produce, and the cases a
 * restore has to refuse.
 *
 * ## Why the tests are not one file
 *
 * The ownership tests and the round-trip tests ask different questions of the
 * same pipeline, and the harness is what they share. A copy of the harness per
 * file is a copy that drifts.
 */
internal fun chatExporter(
    db: AppDatabase,
    fs: FileSystem,
    directory: File,
    snapshot: ReadSnapshot = RoomReadSnapshot(db),
): BackupExporter =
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
        snapshot = snapshot,
        codec = JvmBackupCodec(),
        clock = Clock.System,
        fs = fs,
        cursors = BackupCursorStore(fs = fs, dir = File(directory, "cursor").absolutePath),
        backupDir = directory.absolutePath,
    )

/** The importer that writes [db]. */
internal fun chatImporter(
    db: AppDatabase,
    fs: JvmFileSystem,
    directory: File,
    settings: FakeTasksSettingsRepository,
    chatConversationDao: ChatConversationDao = db.chatConversationDao(),
    chatMessageDao: ChatMessageDao = db.chatMessageDao(),
): BackupImporter =
    BackupImporter(
        log = Logger(loggerConfigInit(CommonWriter()), "backup-chat"),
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
        chatConversationDao = chatConversationDao,
        chatMessageDao = chatMessageDao,
        attachmentStorage = AttachmentStorage(fs, File(directory, "attachments").absolutePath),
        codec = JvmBackupCodec(),
        createFileSource = JvmFileSourceFactory(),
        tasksSettings = settings,
        unitOfWork = RoomUnitOfWork(db),
    )

/**
 * The restore of [sourcePath] into [db], with the chain's [entries] behind it.
 *
 * The harness the tests share: the importer that writes [db], the archive it
 * reads, and the profile it writes under.
 */
internal suspend fun chatImport(
    db: AppDatabase,
    directory: File,
    sourcePath: String,
    targetUserId: UserId,
    settings: FakeTasksSettingsRepository,
    entries: List<ByteArray> = emptyList(),
    keepExistingRows: Boolean = false,
): Result<RestoreResult> =
    chatImporter(db, JvmFileSystem(), directory, settings).import(
        ImportOptions(
            sourcePath = sourcePath,
            targetUserId = targetUserId,
            entries = entries,
            keepExistingRows = keepExistingRows,
        ),
    )

/**
 * One conversation with three messages, written into [db].
 *
 * The third message is a turn that was still generating — the case a restore
 * has to get right — and the first two are a question and its answer.
 */
internal suspend fun seedChatConversation(
    db: AppDatabase,
    owner: UserId,
    conversationId: String = "chat-1",
    prefix: String = "chat",
) {
    db.chatConversationDao().upsertConversation(
        ChatConversationEntity(
            id = conversationId,
            userId = owner.value,
            createdAt = 1_000L,
            updatedAt = 2_000L,
        ),
    )
    val messages =
        listOf(
            ChatMessageEntity(
                id = "$prefix-msg-1",
                conversationId = conversationId,
                userId = owner.value,
                role = PersistedChatRole.User.name,
                content = "How do I export a backup?",
                status = ChatMessageStatus.Completed.name,
                position = 0,
                createdAt = 1_100L,
                updatedAt = 1_100L,
            ),
            ChatMessageEntity(
                id = "$prefix-msg-2",
                conversationId = conversationId,
                userId = owner.value,
                role = PersistedChatRole.Assistant.name,
                content = "Like this.",
                status = ChatMessageStatus.Completed.name,
                position = 1,
                createdAt = 1_200L,
                updatedAt = 1_300L,
            ),
            ChatMessageEntity(
                id = "$prefix-msg-3",
                conversationId = conversationId,
                userId = owner.value,
                role = PersistedChatRole.Assistant.name,
                content = "The answer was cut off",
                status = ChatMessageStatus.InProgress.name,
                position = 2,
                createdAt = 1_400L,
                updatedAt = 1_400L,
            ),
        )
    for (message in messages) {
        db.chatMessageDao().insertMessage(message)
    }
}

/**
 * The archive of [payload], written by hand, and the path it is at.
 *
 * The payload is written as the test says it is, not as an export would write
 * it: an archive that carries a role this build does not know, or a message
 * whose id belongs to another profile, cannot be produced by the exporter —
 * and those are the archives a restore has to refuse.
 */
internal suspend fun writeChatArchive(
    directory: File,
    name: String,
    payload: BackupPayload,
    owner: UserId,
    schemaVersion: Int = BackupFormat.json_schema_version,
): String =
    writeArchiveBytes(
        directory = directory,
        name = name,
        payloadBytes = StableJson.encodeToString(BackupPayload.serializer(), payload).encodeToByteArray(),
        owner = owner,
        schemaVersion = schemaVersion,
        counts = BackupDomain.countsOf(payload),
    )

/**
 * The archive of a payload written as bytes, and the path it is at.
 *
 * The bytes are the payload's own: an archive of an older version is written
 * as the older version wrote it, with the fields that version had and none of
 * the ones it did not.
 */
internal suspend fun writeArchiveBytes(
    directory: File,
    name: String,
    payloadBytes: ByteArray,
    owner: UserId,
    schemaVersion: Int,
    counts: EntityCounts = EntityCounts(),
): String {
    val path = File(directory, name).absolutePath
    val manifest =
        BackupManifest(
            formatVersion = BackupFormat.LEGACY_FORMAT_VERSION,
            appName = BackupFormat.APP_NAME,
            appVersion = "test",
            createdAtEpochMillis = 0L,
            userIdHash = BackupDomain.extractUserIdHash(owner),
            schemaVersion = schemaVersion,
            entityCounts = counts,
            payloadChecksum = BackupDomain.sha256Hex(payloadBytes),
        )
    val manifestBytes = StableJson.encodeToString(BackupManifest.serializer(), manifest).encodeToByteArray()
    JvmBackupCodec()
        .export(manifestBytes, payloadBytes, BackupFormat.ENTRY_JSON_PAYLOAD, emptyList(), path, JvmFileSystem())
        .getOrThrow()
    return path
}
