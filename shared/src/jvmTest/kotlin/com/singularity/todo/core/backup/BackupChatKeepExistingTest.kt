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
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A restore that keeps the rows the account holds, and the transcript.
 *
 * ## What these tests are about
 *
 * "Keep the rows the account has" is a promise about the rows the account
 * holds *before* the restore — it is not a promise about the rows an earlier
 * payload of the same chain wrote. A change of a chain carries the rows the
 * base carries, and a row that travels twice is written twice: for the chat
 * that is an update, because the writer of a chat row puts the archive's row
 * where the account's row stands.
 *
 * So the question here is the one the filter has to answer: does the change
 * of the chain reach the transcript, or is it dropped on the way because the
 * base already wrote that row?
 */
@Tag("slow")
@Tag("slow:data")
class BackupChatKeepExistingTest {
    private val fixtureLazy = lazy { DatabaseTestFixture.onDisk() }
    private val fixture: DatabaseTestFixture by fixtureLazy

    private val sourceDbLazy = lazy { fixture.database("chat-keep-source") }
    private val sourceDb: AppDatabase by sourceDbLazy

    private val targetDbLazy = lazy { fixture.database("chat-keep-target") }
    private val targetDb: AppDatabase by targetDbLazy

    private val repairSettings = FakeTasksSettingsRepository()

    private val owner = UserId("chat-keep-user")

    @AfterTest
    fun tearDown() {
        if (fixtureLazy.isInitialized()) fixture.close()
    }

    /**
     * A change that changes a message changes it, even when the restore keeps
     * the rows the account has.
     *
     * The account holds nothing yet, so nothing is kept — and the change that
     * follows the base carries the same message under the same id with other
     * words. The change is as much the archive as the base is, so the words it
     * carries are the words the transcript ends with.
     */
    @Test
    fun `a change that changes a message changes it when the restore keeps the rows the account has`() =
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
     * A change that changes a conversation changes it, even when the restore
     * keeps the rows the account has.
     *
     * The same promise, on the row that holds the transcript: the change
     * carries the conversation under the same id with another timestamp, and
     * the timestamp that lands is the change's.
     */
    @Test
    fun `a change that changes a conversation changes it when the restore keeps the rows the account has`() =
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
                                    chatConversations =
                                        listOf(
                                            ChatConversationDto(
                                                id = "chat-1",
                                                createdAt = 1_000L,
                                                updatedAt = 9_000L,
                                            ),
                                        ),
                                ),
                            ),
                        ),
                )
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            val conversation = targetDb.chatConversationDao().getByIdForUser("chat-1", owner.value)
            assertEquals(
                9_000L,
                conversation?.updatedAt,
                "the change did not change the conversation",
            )
        }

    /**
     * The account's message at a place is the account's, even when the archive
     * carries another message at that place.
     *
     * A chat message stands at a place in its conversation, and the place is
     * unique: two messages cannot stand at the same place. So the account holds
     * the place as well as the id, and a restore that keeps the rows the
     * account holds keeps the place too: the archive's message does not take
     * the place, because taking it takes the account's message away — and a
     * restore that was asked to leave the account's rows alone is not allowed
     * to take one away.
     */
    @Test
    fun `a restore that keeps the rows the account holds leaves the account's message at its place alone`() =
        runTest {
            seedChatConversation(sourceDb, owner)
            val archive = exportArchive()

            // The account holds a message of its own at the place the archive's
            // first message stands at.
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
                    id = "local-1",
                    conversationId = "chat-1",
                    userId = owner.value,
                    role = PersistedChatRole.User.name,
                    content = "My own word.",
                    status = ChatMessageStatus.Completed.name,
                    position = 0,
                    createdAt = 1_000L,
                    updatedAt = 1_000L,
                ),
            )

            val restored = import(archive)
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            val messages = targetDb.chatMessageDao().listByConversationForUser("chat-1", owner.value)
            val atZero = messages.single { it.position == 0 }
            assertEquals("local-1", atZero.id, "the account's message was taken away")
            assertEquals("My own word.", atZero.content, "the account's message was taken away")
            assertTrue(
                messages.none { it.id == "chat-msg-1" },
                "the archive's message took the place the account's message stood at",
            )
        }

    /** The archive of the source account, written into the fixture's directory. */
    private suspend fun exportArchive(): String {
        val fs = JvmFileSystem()
        val destPath = File(fixture.directory(), "chat-keep.zip").absolutePath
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
            keepExistingRows = true,
        )

    /** The change that carries [payload], as the chain carries a change. */
    private fun delta(payload: BackupPayload): ByteArray =
        StableJson
            .encodeToString(
                BackupDelta.serializer(),
                BackupDelta(schemaVersion = BackupFormat.json_schema_version, cursor = 0L, payload = payload),
            ).encodeToByteArray()
}
