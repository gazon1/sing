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
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The built-in chat transcript survives the real archive.
 *
 * The transcript is what the user and the assistant said to each other. Before
 * payload v9 the archive left it behind: a restored account had every task and
 * every note and an empty chat, and the person found that out only after the
 * old device was gone.
 *
 * The test runs the pipeline the app runs — the real exporter, the real codec,
 * the real importer — against two real databases. A DTO-level assertion would
 * prove the mapper and nothing else; the question here is whether the archive
 * carries the transcript and the restore puts it back.
 */
@Tag("slow")
@Tag("slow:data")
class BackupChatRoundTripTest {
    private val fixtureLazy = lazy { DatabaseTestFixture.onDisk() }
    private val fixture: DatabaseTestFixture by fixtureLazy

    private val sourceDbLazy = lazy { fixture.database("chat-source") }
    private val sourceDb: AppDatabase by sourceDbLazy

    private val targetDbLazy = lazy { fixture.database("chat-target") }
    private val targetDb: AppDatabase by targetDbLazy

    private val repairSettings = FakeTasksSettingsRepository()

    @AfterTest
    fun tearDown() {
        if (fixtureLazy.isInitialized()) fixture.close()
    }

    @Test
    fun `the transcript comes back with its ids, its order and its words`() =
        runTest {
            val owner = UserId("chat-user")
            seedChatConversation(sourceDb, owner)

            val fs = JvmFileSystem()
            val destPath = File(fixture.directory(), "chat-round-trip.zip").absolutePath

            val exported =
                chatExporter(sourceDb, fs, fixture.directory()).export(
                    exportOptions {
                        this.userId = owner
                        this.destPath = destPath
                        includeAttachments = false
                    },
                )
            assertTrue(exported.isSuccess, "export failed: ${exported.exceptionOrNull()}")

            val restored =
                chatImporter(targetDb, fs, fixture.directory(), repairSettings).import(
                    importOptions {
                        sourcePath = destPath
                        targetUserId = owner
                    },
                )
            assertTrue(restored.isSuccess, "import failed: ${restored.exceptionOrNull()}")

            val conversation = targetDb.chatConversationDao().getByIdForUser("chat-1", owner.value)
            assertTrue(conversation != null, "the conversation did not come back")
            assertEquals(1_000L, conversation.createdAt, "the conversation's creation time must survive")
            assertEquals(2_000L, conversation.updatedAt, "the conversation's last change must survive")

            val messages = targetDb.chatMessageDao().listByConversationForUser("chat-1", owner.value)
            assertEquals(3, messages.size, "the transcript lost a message: ${messages.map { it.id }}")

            val question = messages.single { it.id == "chat-msg-1" }
            assertEquals(PersistedChatRole.User.name, question.role, "the question lost its author")
            assertEquals("How do I export a backup?", question.content, "the words of the question changed")
            assertEquals(0, question.position, "the first message lost its place in the transcript")
            assertEquals(1_100L, question.createdAt, "the question's time must survive")

            val answer = messages.single { it.id == "chat-msg-2" }
            assertEquals(PersistedChatRole.Assistant.name, answer.role, "the answer lost its author")
            assertEquals("Like this.", answer.content, "the words of the answer changed")
            assertEquals(1, answer.position, "the answer lost its place in the transcript")
            assertEquals(
                ChatMessageStatus.Completed.name,
                answer.status,
                "a finished turn must come back finished",
            )

            val positions = messages.map { it.position }
            assertEquals(
                listOf(0, 1, 2),
                positions.sorted(),
                "the transcript lost its order",
            )
        }

    @Test
    fun `a generation that was still running comes back interrupted, never replayed`() =
        runTest {
            val owner = UserId("chat-user")
            seedChatConversation(sourceDb, owner)

            val fs = JvmFileSystem()
            val destPath = File(fixture.directory(), "chat-in-progress.zip").absolutePath

            val exported =
                chatExporter(sourceDb, fs, fixture.directory()).export(
                    exportOptions {
                        this.userId = owner
                        this.destPath = destPath
                        includeAttachments = false
                    },
                )
            assertTrue(exported.isSuccess, "export failed: ${exported.exceptionOrNull()}")

            val restored =
                chatImporter(targetDb, fs, fixture.directory(), repairSettings).import(
                    importOptions {
                        sourcePath = destPath
                        targetUserId = owner
                    },
                )
            assertTrue(restored.isSuccess, "import failed: ${restored.exceptionOrNull()}")

            val running =
                targetDb
                    .chatMessageDao()
                    .listByConversationForUser("chat-1", owner.value)
                    .single { it.id == "chat-msg-3" }
            assertEquals(
                ChatMessageStatus.Interrupted.name,
                running.status,
                "a turn that was still generating must come back interrupted: a restore that leaves it " +
                    "in progress would replay it, and the user would see a second answer to a question " +
                    "that was already answered",
            )
            assertEquals(
                "The answer was cut off",
                running.content,
                "the partial text of an interrupted turn must survive",
            )
        }

    @Test
    fun `another profile's transcript does not come along`() =
        runTest {
            val owner = UserId("chat-user")
            val other = UserId("other-chat-user")
            seedChatConversation(sourceDb, owner)
            seedChatConversation(sourceDb, other, conversationId = "other-1", prefix = "other")

            val fs = JvmFileSystem()
            val destPath = File(fixture.directory(), "chat-isolation.zip").absolutePath

            val exported =
                chatExporter(sourceDb, fs, fixture.directory()).export(
                    exportOptions {
                        this.userId = owner
                        this.destPath = destPath
                        includeAttachments = false
                    },
                )
            assertTrue(exported.isSuccess, "export failed: ${exported.exceptionOrNull()}")

            val restored =
                chatImporter(targetDb, fs, fixture.directory(), repairSettings).import(
                    importOptions {
                        sourcePath = destPath
                        targetUserId = owner
                    },
                )
            assertTrue(restored.isSuccess, "import failed: ${restored.exceptionOrNull()}")

            val conversations = targetDb.chatConversationDao().listAllForUser(owner.value)
            assertEquals(
                listOf("chat-1"),
                conversations.map { it.id },
                "the archive carried another profile's transcript",
            )
            assertTrue(
                targetDb.chatConversationDao().getByIdForUser("other-1", other.value) == null,
                "another profile's conversation came back",
            )
        }

    @Test
    fun `the manifest counts the transcript`() =
        runTest {
            val owner = UserId("chat-user")
            seedChatConversation(sourceDb, owner)

            val fs = JvmFileSystem()
            val destPath = File(fixture.directory(), "chat-counts.zip").absolutePath

            val exported =
                chatExporter(sourceDb, fs, fixture.directory()).export(
                    exportOptions {
                        this.userId = owner
                        this.destPath = destPath
                        includeAttachments = false
                    },
                )
            assertTrue(exported.isSuccess, "export failed: ${exported.exceptionOrNull()}")

            val manifest = readManifest(destPath)
            assertEquals(1, manifest.entityCounts.chatConversations, "the manifest does not count the conversations")
            assertEquals(3, manifest.entityCounts.chatMessages, "the manifest does not count the messages")
        }

    /**
     * An export of a transcript it cannot place refuses.
     *
     * A message hangs off a conversation by a foreign key, so a message whose
     * conversation is not among the conversations of this profile has nothing
     * to hang off. An archive that carries such a message cannot be restored:
     * the restore would refuse it. So the export says so instead of writing an
     * archive that lies about what it holds.
     */
    @Test
    fun `an export of a transcript it cannot place refuses`() =
        runTest {
            val owner = UserId("chat-user")
            val other = UserId("other-user")
            // A conversation of another profile, and a message of this one
            // hanging off it — a state the chat itself does not write, and the
            // archive cannot carry.
            sourceDb.chatConversationDao().upsertConversation(
                ChatConversationEntity(
                    id = "chat-x",
                    userId = other.value,
                    createdAt = 1_000L,
                    updatedAt = 2_000L,
                ),
            )
            sourceDb.chatMessageDao().insertMessage(
                ChatMessageEntity(
                    id = "chat-msg-x",
                    conversationId = "chat-x",
                    userId = owner.value,
                    role = "user",
                    content = "A question with nowhere to hang",
                    status = ChatMessageStatus.Completed.name,
                    position = 0,
                    createdAt = 1_100L,
                    updatedAt = 1_100L,
                ),
            )

            val fs = JvmFileSystem()
            val destPath = File(fixture.directory(), "chat-misplaced.zip").absolutePath
            val exported =
                chatExporter(sourceDb, fs, fixture.directory()).export(
                    exportOptions {
                        this.userId = owner
                        this.destPath = destPath
                        includeAttachments = false
                    },
                )
            val failure = exported.exceptionOrNull()
            assertIs<BackupPayloadError.InvalidChatTranscript>(
                failure,
                "the export must refuse a transcript it cannot place: $failure",
            )
        }

    /** Reads the manifest out of the written archive. */
    private suspend fun readManifest(path: String): BackupManifest {
        val read = JvmBackupCodec().import(path, JvmFileSystem()).getOrThrow()
        return StableJson.decodeFromString(
            BackupManifest.serializer(),
            read.manifestBytes.decodeToString(),
        )
    }
}
