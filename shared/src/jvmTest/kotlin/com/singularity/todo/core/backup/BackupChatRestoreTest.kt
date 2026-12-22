package com.singularity.todo.core.backup

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.feature.ai.chat.data.ChatConversationEntity
import com.singularity.todo.feature.ai.chat.data.ChatMessageEntity
import com.singularity.todo.feature.ai.chat.persistence.ChatMessageStatus
import com.singularity.todo.feature.ai.chat.persistence.PersistedChatRole
import com.singularity.todo.test.fakes.FakeTasksSettingsRepository
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What a restore does to a transcript that is already there.
 *
 * ## What these tests are about
 *
 * The transcript is the one kind of row a restore cannot write and leave the
 * rest of the account alone: the messages of a conversation stand at fixed
 * places, and the place is unique. So the questions here are the ones the
 * importer has to answer once and for all — what happens to a conversation the
 * account already holds, what happens to the message that stands where the
 * archive's message wants to be, what a change adds and what a change takes
 * out — and what happens when the write fails halfway.
 *
 * The answers are the importer's, and they are the ones this file pins:
 *
 * - The archive's transcript is written over the account's: the messages the
 *   archive carries are the messages the conversation holds.
 * - The account's own messages that the archive does not mention stay: the
 *   archive is not the account's keeper.
 * - A message that stands at the archive's place gives way — under the profile
 *   being restored into, and under no other.
 */
@Tag("slow")
@Tag("slow:data")
class BackupChatRestoreTest {
    private val fixtureLazy = lazy { DatabaseTestFixture.onDisk() }
    private val fixture: DatabaseTestFixture by fixtureLazy

    private val sourceDbLazy = lazy { fixture.database("chat-restore-source") }
    private val sourceDb: AppDatabase by sourceDbLazy

    private val targetDbLazy = lazy { fixture.database("chat-restore-target") }
    private val targetDb: AppDatabase by targetDbLazy

    private val repairSettings = FakeTasksSettingsRepository()

    private val owner = UserId("chat-user")

    @AfterTest
    fun tearDown() {
        if (fixtureLazy.isInitialized()) fixture.close()
    }

    /**
     * A restore over a conversation that is already there writes the archive's
     * transcript.
     *
     * The account holds the conversation and a message of its own that the
     * archive does not mention. The archive's messages are the conversation's
     * messages after the restore; the account's own message is not the
     * archive's to take away, so it stays.
     */
    @Test
    fun `a restore over a conversation that is already there writes the archive's transcript`() =
        runTest {
            seedChatConversation(sourceDb, owner)
            targetDb.chatConversationDao().upsertConversation(
                ChatConversationEntity(
                    id = "chat-1",
                    userId = owner.value,
                    createdAt = 5_000L,
                    updatedAt = 6_000L,
                ),
            )
            targetDb.chatMessageDao().insertMessage(
                ChatMessageEntity(
                    id = "own-msg",
                    conversationId = "chat-1",
                    userId = owner.value,
                    role = PersistedChatRole.User.name,
                    content = "A question of my own",
                    status = ChatMessageStatus.Completed.name,
                    position = 5,
                    createdAt = 7_000L,
                    updatedAt = 7_000L,
                ),
            )

            val archive = exportArchive()
            val restored = import(archive)
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            val conversation = targetDb.chatConversationDao().getByIdForUser("chat-1", owner.value)
            assertEquals(
                1_000L,
                conversation?.createdAt,
                "the archive's conversation did not come back over the account's own",
            )
            assertEquals(
                2_000L,
                conversation?.updatedAt,
                "the archive's conversation did not come back over the account's own",
            )

            val messages = targetDb.chatMessageDao().listByConversationForUser("chat-1", owner.value)
            assertEquals(
                listOf("chat-msg-1", "chat-msg-2", "chat-msg-3", "own-msg"),
                messages.map { it.id },
                "the archive's transcript did not come back, or the account's own message was taken away",
            )
        }

    /**
     * A message that stands at the archive's place gives way.
     *
     * The place of a message in its conversation is unique, so two messages
     * cannot stand at the same place. The archive's message stands there after
     * the restore, and the message that was there is gone — under the profile
     * being restored into.
     */
    @Test
    fun `a message that stands at the archive's place gives way`() =
        runTest {
            seedChatConversation(sourceDb, owner)
            targetDb.chatConversationDao().upsertConversation(
                ChatConversationEntity(
                    id = "chat-1",
                    userId = owner.value,
                    createdAt = 1_000L,
                    updatedAt = 2_000L,
                ),
            )
            targetDb.chatMessageDao().insertMessage(
                ChatMessageEntity(
                    id = "own-msg",
                    conversationId = "chat-1",
                    userId = owner.value,
                    role = PersistedChatRole.Assistant.name,
                    content = "An answer of my own",
                    status = ChatMessageStatus.Completed.name,
                    position = 1,
                    createdAt = 7_000L,
                    updatedAt = 7_000L,
                ),
            )

            val archive = exportArchive()
            val restored = import(archive)
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            val messages = targetDb.chatMessageDao().listByConversationForUser("chat-1", owner.value)
            assertEquals(
                listOf("chat-msg-1", "chat-msg-2", "chat-msg-3"),
                messages.map { it.id },
                "the message that stood at the archive's place did not give way",
            )
            assertEquals(
                "Like this.",
                messages.single { it.id == "chat-msg-2" }.content,
                "the archive's message did not take the place",
            )
        }

    /**
     * A change that adds a message adds it.
     *
     * The chain is a base and the changes that follow it, and a change is
     * applied like the base is: the message the change carries is written, and
     * the transcript reads as the base plus the change.
     */
    @Test
    fun `a change that adds a message adds it`() =
        runTest {
            seedChatConversation(sourceDb, owner)
            val archive = exportArchive()

            val restored =
                import(
                    archive,
                    entries =
                        listOf(
                            delta(
                                BackupPayload(
                                    schemaVersion = BackupFormat.json_schema_version,
                                    chatMessages =
                                        listOf(
                                            ChatMessageDto(
                                                id = "chat-msg-4",
                                                conversationId = "chat-1",
                                                role = "user",
                                                content = "And the settings?",
                                                status = "completed",
                                                position = 3,
                                                createdAt = 1_500L,
                                                updatedAt = 1_500L,
                                            ),
                                        ),
                                ),
                            ),
                        ),
                )
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            val messages = targetDb.chatMessageDao().listByConversationForUser("chat-1", owner.value)
            assertEquals(
                listOf("chat-msg-1", "chat-msg-2", "chat-msg-3", "chat-msg-4"),
                messages.map { it.id },
                "the change did not add its message",
            )
        }

    /**
     * A change that changes a message changes it.
     *
     * The change carries the same message under the same id, with other
     * words: the archive's transcript is the account's transcript, and the
     * change is as much the archive as the base is.
     */
    @Test
    fun `a change that changes a message changes it`() =
        runTest {
            seedChatConversation(sourceDb, owner)
            val archive = exportArchive()

            val restored =
                import(
                    archive,
                    entries =
                        listOf(
                            delta(
                                BackupPayload(
                                    schemaVersion = BackupFormat.json_schema_version,
                                    chatMessages =
                                        listOf(
                                            ChatMessageDto(
                                                id = "chat-msg-2",
                                                conversationId = "chat-1",
                                                role = "assistant",
                                                content = "Like this, and this.",
                                                status = "completed",
                                                position = 1,
                                                createdAt = 1_200L,
                                                updatedAt = 1_600L,
                                            ),
                                        ),
                                ),
                            ),
                        ),
                )
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            val message =
                targetDb
                    .chatMessageDao()
                    .listByConversationForUser("chat-1", owner.value)
                    .single { it.id == "chat-msg-2" }
            assertEquals(
                "Like this, and this.",
                message.content,
                "the change did not change the message",
            )
        }

    /**
     * A change that removes a message takes it out.
     *
     * The message is gone in the account the change came from, and the change
     * says so by naming it — the same way a removed conversation is named.
     */
    @Test
    fun `a change that removes a message takes it out`() =
        runTest {
            seedChatConversation(sourceDb, owner)
            val archive = exportArchive()

            val restored =
                import(
                    archive,
                    entries =
                        listOf(
                            delta(
                                BackupPayload(
                                    schemaVersion = BackupFormat.json_schema_version,
                                    removals =
                                        mapOf(
                                            BackupEntityKind.CHAT_MESSAGES to listOf("chat-msg-2"),
                                        ),
                                ),
                            ),
                        ),
                )
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            val messages = targetDb.chatMessageDao().listByConversationForUser("chat-1", owner.value)
            assertEquals(
                listOf("chat-msg-1", "chat-msg-3"),
                messages.map { it.id },
                "the change did not take the message out",
            )
        }

    /**
     * A restore over a transcript that is already there leaves it interrupted.
     *
     * The second restore of the same archive meets the turn the first one
     * brought back interrupted. A turn that did not finish stays a turn that
     * did not finish: a restore that turned it back into a running turn would
     * replay it, and the user would see a second answer to a question that
     * was already answered.
     */
    @Test
    fun `a restore over a transcript that is already there leaves it interrupted`() =
        runTest {
            seedChatConversation(sourceDb, owner)
            val archive = exportArchive()

            assertTrue(import(archive).isSuccess, "the first restore failed")
            assertTrue(import(archive).isSuccess, "the second restore failed")

            val running =
                targetDb
                    .chatMessageDao()
                    .listByConversationForUser("chat-1", owner.value)
                    .single { it.id == "chat-msg-3" }
            assertEquals(
                ChatMessageStatus.Interrupted.name,
                running.status,
                "a turn that was already interrupted must stay interrupted",
            )
            assertEquals(
                "The answer was cut off",
                running.content,
                "the partial text of an interrupted turn must survive a second restore",
            )
            assertEquals(
                3,
                targetDb.chatMessageDao().listByConversationForUser("chat-1", owner.value).size,
                "the second restore wrote a second copy of the transcript",
            )
        }

    /**
     * A change that removes a conversation takes it and its messages out.
     *
     * The messages hang off the conversation by a foreign key with a cascade,
     * so the conversation's removal takes them with it — and the change says
     * so in the one way it can: by naming the conversation that is gone.
     */
    @Test
    fun `a change that removes a conversation takes it and its messages out`() =
        runTest {
            seedChatConversation(sourceDb, owner)
            val archive = exportArchive()

            val restored =
                import(
                    archive,
                    entries =
                        listOf(
                            delta(
                                BackupPayload(
                                    schemaVersion = BackupFormat.json_schema_version,
                                    removals =
                                        mapOf(
                                            BackupEntityKind.CHAT_CONVERSATIONS to listOf("chat-1"),
                                        ),
                                ),
                            ),
                        ),
                )
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            assertTrue(
                targetDb.chatConversationDao().getByIdForUser("chat-1", owner.value) == null,
                "the conversation the change says is gone must not come back",
            )
            assertTrue(
                targetDb.chatMessageDao().listAllForUser(owner.value).isEmpty(),
                "the messages of the conversation that is gone must go with it",
            )
            val counts = restored.getOrThrow().entityCounts
            assertEquals(
                0,
                counts.chatConversations,
                "the report must not name a conversation the account does not hold",
            )
            assertEquals(
                0,
                counts.chatMessages,
                "the report must not name messages the account does not hold",
            )
        }

    /**
     * A conversation that comes back under the same id comes back empty.
     *
     * The change removes the conversation, and the messages go with it — the
     * key cascades. A later change creates the conversation again, under the
     * same id: what it creates is a new conversation, and the messages of the
     * old one do not come back with it. The report has to say so: it is the
     * count of what the account holds, and the account holds one conversation
     * and no message.
     */
    @Test
    fun `a conversation that comes back under the same id comes back empty`() =
        runTest {
            seedChatConversation(sourceDb, owner)
            val archive = exportArchive()

            val restored =
                import(
                    archive,
                    entries =
                        listOf(
                            delta(
                                BackupPayload(
                                    schemaVersion = BackupFormat.json_schema_version,
                                    removals =
                                        mapOf(
                                            BackupEntityKind.CHAT_CONVERSATIONS to listOf("chat-1"),
                                        ),
                                ),
                            ),
                            delta(
                                BackupPayload(
                                    schemaVersion = BackupFormat.json_schema_version,
                                    chatConversations =
                                        listOf(
                                            ChatConversationDto(
                                                id = "chat-1",
                                                createdAt = 3_000L,
                                                updatedAt = 3_000L,
                                            ),
                                        ),
                                ),
                            ),
                        ),
                )
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            assertTrue(
                targetDb.chatConversationDao().getByIdForUser("chat-1", owner.value) != null,
                "the conversation the change creates again must come back",
            )
            assertTrue(
                targetDb.chatMessageDao().listAllForUser(owner.value).isEmpty(),
                "the messages of the conversation that was taken out must not come back",
            )
            val counts = restored.getOrThrow().entityCounts
            assertEquals(
                1,
                counts.chatConversations,
                "the report must name the conversation the account holds",
            )
            assertEquals(
                0,
                counts.chatMessages,
                "the report must not name the messages of the conversation that was taken out",
            )
        }

    /**
     * A chain of older payloads restores after the step that reads them.
     *
     * The step that moves a payload from v8 to v9 is applied to every payload
     * of the chain, not only to the base: a change written before the step
     * would otherwise be read as a payload of a shape the restore does not
     * know.
     */
    @Test
    fun `a chain of older payloads restores after the step that reads them`() =
        runTest {
            val base =
                writeArchiveBytes(
                    directory = fixture.directory(),
                    name = "v8-base.zip",
                    payloadBytes =
                        v8Payload(
                            taskId = "task-1",
                            title = "A task",
                        ).encodeToByteArray(),
                    owner = owner,
                    schemaVersion = 8,
                )
            val change = v8Delta(taskId = "task-2", title = "Another task")

            val restored = import(base, entries = listOf(change))
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            assertEquals(
                listOf("task-1", "task-2"),
                targetDb.taskDao().listAllForUser(owner.value).map { it.id },
                "the chain of older payloads did not restore",
            )
        }

    /**
     * A restore that fails while writing a message leaves the account as it
     * was.
     *
     * The archive carries a task and a message whose conversation is not
     * there: the message has nothing to hang off, so the archive is refused —
     * and the write of the task that came before it has to go with it. A
     * restore that leaves the task behind has restored half an archive.
     */
    @Test
    fun `a restore that fails while writing a message leaves the account as it was`() =
        runTest {
            val archive =
                writeChatArchive(
                    directory = fixture.directory(),
                    name = "broken-message.zip",
                    owner = owner,
                    payload =
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
                            tasks = listOf(TaskDto(id = "task-1", title = "A task", createdAt = 1L, updatedAt = 1L)),
                            chatMessages =
                                listOf(
                                    ChatMessageDto(
                                        id = "chat-msg-1",
                                        conversationId = "chat-missing",
                                        role = "user",
                                        content = "A question",
                                        status = "completed",
                                        position = 0,
                                        createdAt = 1_100L,
                                        updatedAt = 1_100L,
                                    ),
                                ),
                        ),
                )

            val restored = import(archive)
            val failure = restored.exceptionOrNull()
            assertIs<BackupPayloadError.InvalidChatTranscript>(
                failure,
                "the restore must fail: the message has no conversation to hang off — $failure",
            )
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "the failed restore left the task it had written behind",
            )
        }

    /** The archive of the source account, written into the fixture's directory. */
    private suspend fun exportArchive(): String {
        val fs = JvmFileSystem()
        val destPath = File(fixture.directory(), "chat-restore.zip").absolutePath
        val exported =
            chatExporter(sourceDb, fs, fixture.directory())
                .export(
                    exportOptions {
                        this.userId = owner
                        this.destPath = destPath
                        includeAttachments = false
                    },
                )
        assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")
        return destPath
    }

    /** The restore of [sourcePath], with the chain's [entries] behind it. */
    private suspend fun import(
        sourcePath: String,
        entries: List<ByteArray> = emptyList(),
    ): Result<RestoreResult> =
        chatImport(
            db = targetDb,
            directory = fixture.directory(),
            sourcePath = sourcePath,
            targetUserId = owner,
            settings = repairSettings,
            entries = entries,
        )

    /** The change that carries [payload], as the chain carries a change. */
    private fun delta(
        payload: BackupPayload,
        schemaVersion: Int = BackupFormat.json_schema_version,
    ): ByteArray =
        StableJson
            .encodeToString(
                BackupDelta.serializer(),
                BackupDelta(schemaVersion = schemaVersion, cursor = 0L, payload = payload),
            ).encodeToByteArray()

    /**
     * The payload of a v8 archive: the account's rows, and no transcript.
     *
     * A v8 payload does not carry the chat at all — the tables were added to
     * the database after the format was last shaped — so the field is not in
     * the JSON, and the step to v9 is what says so.
     */
    private fun v8Payload(
        taskId: String,
        title: String,
    ): String =
        buildJsonObject {
            put("schemaVersion", 8)
            put(
                "tasks",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("id", taskId)
                            put("title", title)
                            put("createdAt", 1L)
                            put("updatedAt", 1L)
                        },
                    )
                },
            )
        }.toString()

    /**
     * The change of a v8 chain, as the chain carries a change.
     *
     * A change of an older version is written as that version wrote it: the
     * step that reads it is applied to the change as well as to the base.
     */
    private fun v8Delta(
        taskId: String,
        title: String,
    ): ByteArray =
        buildJsonObject {
            put("schemaVersion", 8)
            put("cursor", 0L)
            put(
                "payload",
                buildJsonObject {
                    put("schemaVersion", 8)
                    put(
                        "tasks",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("id", taskId)
                                    put("title", title)
                                    put("createdAt", 1L)
                                    put("updatedAt", 1L)
                                },
                            )
                        },
                    )
                },
            )
        }.toString().encodeToByteArray()
}
