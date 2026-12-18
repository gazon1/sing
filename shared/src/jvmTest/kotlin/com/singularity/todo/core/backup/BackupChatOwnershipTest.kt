package com.singularity.todo.core.backup

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.ai.chat.data.ChatMessageDao
import com.singularity.todo.feature.ai.chat.data.ChatMessageEntity
import com.singularity.todo.feature.ai.chat.data.ChatOwnerRow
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
 * A restore does not take another profile's transcript.
 *
 * ## The defect this prevents
 *
 * The ids of the chat tables are the primary key on their own: the id says
 * which row a message is, and not whose it is. A restore that resolved a
 * conflict by that id — as an upsert does — wrote the row under the profile
 * being restored into, and the conversation of one profile moved to another.
 * The words of one profile's chat became another profile's chat, and the
 * profile they came from lost them.
 *
 * The rules the restore follows now:
 *
 * - A row of another profile is never written over, and never taken out.
 * - A restore that meets one refuses, and the refusal happens before the
 *   first row of the chain is written.
 * - A restore into the profile that owns the transcript still works.
 *
 * The test drives the real pipeline — the real exporter, the real codec, the
 * real importer — against a real database, because the question is what the
 * rows of the database say afterwards.
 */
@Tag("slow")
@Tag("slow:data")
class BackupChatOwnershipTest {
    private val fixtureLazy = lazy { DatabaseTestFixture.onDisk() }
    private val fixture: DatabaseTestFixture by fixtureLazy

    private val dbLazy = lazy { fixture.database("chat-ownership") }
    private val db: AppDatabase by dbLazy

    private val repairSettings = FakeTasksSettingsRepository()

    @AfterTest
    fun tearDown() {
        if (fixtureLazy.isInitialized()) fixture.close()
    }

    /**
     * The transcript of one profile is not taken over by another.
     *
     * The archive is profile A's, the profile being restored into is profile
     * B, and the database holds profile A's conversation under the very id the
     * archive carries. Before the fix the restore wrote that row under
     * profile B: the conversation moved, and profile A lost it.
     */
    @Test
    fun `the transcript of one profile is not taken over by another`() =
        runTest {
            val owner = UserId("profile-a")
            val other = UserId("profile-b")
            seedChatConversation(db, owner)

            val archive = exportArchive(owner, "profile-a.zip")

            val restored =
                chatImporter(db, JvmFileSystem(), fixture.directory(), repairSettings)
                    .import(
                        importOptions {
                            sourcePath = archive
                            targetUserId = other
                        },
                    )

            val failure = restored.exceptionOrNull()
            assertIs<BackupPayloadError.ForeignProfileOwnership>(
                failure,
                "the restore must refuse to take another profile's transcript: $failure",
            )

            val conversation = db.chatConversationDao().getByIdForUser("chat-1", owner.value)
            assertEquals(
                owner.value,
                conversation?.userId,
                "the conversation changed owners: the archive of one profile moved to another",
            )
            assertEquals(
                1_000L,
                conversation?.createdAt,
                "the conversation of the other profile was rewritten",
            )
            assertEquals(
                3,
                db.chatMessageDao().listByConversationForUser("chat-1", owner.value).size,
                "the messages of the other profile were taken away",
            )
            assertTrue(
                db.chatConversationDao().listAllForUser(other.value).isEmpty(),
                "the profile being restored into got a transcript it does not own",
            )
            assertTrue(
                db.chatMessageDao().listAllForUser(other.value).isEmpty(),
                "the profile being restored into got a transcript it does not own",
            )
        }

    /**
     * A message of another profile is not taken over either.
     *
     * The conversation is not in conflict here — the archive carries no
     * conversation at all, only a message whose id belongs to profile A, and
     * it names a conversation profile B owns. The message is the conflict, and
     * the restore has to refuse it on its own.
     */
    @Test
    fun `a message of another profile is not taken over`() =
        runTest {
            val owner = UserId("profile-a")
            val other = UserId("profile-b")
            seedChatConversation(db, owner, conversationId = "chat-a", prefix = "a")
            seedChatConversation(db, other, conversationId = "chat-b", prefix = "b")

            val archive =
                writeChatArchive(
                    directory = fixture.directory(),
                    name = "foreign-message.zip",
                    owner = owner,
                    payload =
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
                            chatMessages =
                                listOf(
                                    ChatMessageDto(
                                        id = "a-msg-1",
                                        conversationId = "chat-b",
                                        role = "user",
                                        content = "How do I export a backup?",
                                        status = "completed",
                                        position = 0,
                                        createdAt = 1_100L,
                                        updatedAt = 1_100L,
                                    ),
                                ),
                        ),
                )

            val restored =
                chatImporter(db, JvmFileSystem(), fixture.directory(), repairSettings)
                    .import(
                        importOptions {
                            sourcePath = archive
                            targetUserId = other
                        },
                    )

            val failure = restored.exceptionOrNull()
            assertIs<BackupPayloadError.ForeignProfileOwnership>(
                failure,
                "the restore must refuse to take another profile's message: $failure",
            )
            assertEquals(
                listOf("a-msg-1", "a-msg-2", "a-msg-3"),
                db.chatMessageDao().listAllForUser(owner.value).map { it.id },
                "the messages of the other profile were changed",
            )
            assertEquals(
                listOf("b-msg-1", "b-msg-2", "b-msg-3"),
                db.chatMessageDao().listAllForUser(other.value).map { it.id },
                "the refused restore left a partly written transcript behind",
            )
        }

    /**
     * A restore into the profile that owns the transcript still works.
     *
     * The refusal is about another profile's row, not about the transcript: a
     * restore of the account's own archive into its own profile is the case
     * the feature exists for.
     */
    @Test
    fun `a restore into the profile that owns the transcript still works`() =
        runTest {
            val owner = UserId("profile-a")
            seedChatConversation(db, owner)

            val archive = exportArchive(owner, "profile-a.zip")

            val restored =
                chatImporter(db, JvmFileSystem(), fixture.directory(), repairSettings)
                    .import(
                        importOptions {
                            sourcePath = archive
                            targetUserId = owner
                        },
                    )
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            val conversation = db.chatConversationDao().getByIdForUser("chat-1", owner.value)
            assertEquals(
                owner.value,
                conversation?.userId,
                "the conversation did not come back under its own profile",
            )
            assertEquals(
                3,
                db.chatMessageDao().listByConversationForUser("chat-1", owner.value).size,
                "the transcript did not come back",
            )
        }

    /** The archive of [owner]'s account, written into the fixture's directory. */
    private suspend fun exportArchive(
        owner: UserId,
        name: String,
    ): String {
        val fs = JvmFileSystem()
        val destPath = File(fixture.directory(), name).absolutePath
        val exported =
            chatExporter(db, fs, fixture.directory())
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

    /**
     * The conflict is found even when it stands at the end of a long transcript.
     *
     * The restore asks who owns the ids it is about to write, and it asks it
     * of a whole list at a time — the list is longer than one statement may
     * bind, so it is read in pieces. A conflict that stands in the last piece
     * has to be found there too, and has to be found before the first row of
     * the transcript is written.
     */
    @Test
    fun `a conflict at the end of a long transcript is still found`() =
        runTest {
            val owner = UserId("profile-a")
            val other = UserId("profile-b")
            val messages = longTranscript("chat-long")
            val lastId = messages.last().id
            val countingMessages = CountingChatMessageDao(db.chatMessageDao())

            // The last message of the transcript is already another profile's.
            seedChatConversation(db, other, conversationId = "chat-b", prefix = "b")
            db.chatMessageDao().insertMessage(foreignMessage(lastId, "chat-b", other))

            val archive = longTranscriptArchive("long-transcript.zip", owner, messages)

            val restored =
                chatImporter(
                    db,
                    JvmFileSystem(),
                    fixture.directory(),
                    repairSettings,
                    chatMessageDao = countingMessages,
                ).import(
                    importOptions {
                        sourcePath = archive
                        targetUserId = owner
                    },
                )

            val failure = restored.exceptionOrNull()
            assertIs<BackupPayloadError.ForeignProfileOwnership>(
                failure,
                "the restore must refuse the transcript that carries another profile's message: $failure",
            )
            assertEquals(lastId, failure.id, "the refusal must name the row in conflict")
            assertEquals("chat_messages", failure.table, "the refusal must name the table in conflict")
            assertEquals(
                listOf(500, 100),
                countingMessages.batchSizes,
                "the owners of the transcript were not read in batches",
            )
            assertTrue(
                countingMessages.singleIds.isEmpty(),
                "the owners were asked for one id at a time, and the conflict was found on the " +
                    "write path instead of before the first write",
            )

            assertTrue(
                db.chatConversationDao().listAllForUser(owner.value).isEmpty(),
                "the refused restore left a conversation behind",
            )
            assertTrue(
                db.chatMessageDao().listAllForUser(owner.value).isEmpty(),
                "the refused restore left a transcript behind",
            )
            val otherMessages = db.chatMessageDao().listAllForUser(other.value)
            assertEquals(
                setOf("b-msg-1", "b-msg-2", "b-msg-3", lastId),
                otherMessages.map { it.id }.toSet(),
                "the row of the other profile was changed",
            )
        }

    /**
     * A long transcript comes back whole.
     *
     * The owners are read in pieces because a statement may not bind more than
     * so many ids, and the pieces have to add up: a transcript that is longer
     * than one piece is a transcript that is restored entirely, and not the
     * part of it that happened to fit in the first piece.
     */
    @Test
    fun `a long transcript comes back whole`() =
        runTest {
            val owner = UserId("profile-a")
            val messages = longTranscript("chat-long")
            val countingMessages = CountingChatMessageDao(db.chatMessageDao())

            val archive = longTranscriptArchive("long-transcript.zip", owner, messages)

            val restored =
                chatImporter(
                    db,
                    JvmFileSystem(),
                    fixture.directory(),
                    repairSettings,
                    chatMessageDao = countingMessages,
                ).import(
                    importOptions {
                        sourcePath = archive
                        targetUserId = owner
                    },
                )
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")
            assertEquals(
                listOf(500, 100),
                countingMessages.batchSizes,
                "the owners of the transcript were not read in batches",
            )
            assertTrue(
                countingMessages.singleIds.isEmpty(),
                "the owners were asked for one id at a time",
            )

            val restoredMessages = db.chatMessageDao().listByConversationForUser("chat-long", owner.value)
            assertEquals(
                messages.size,
                restoredMessages.size,
                "the transcript came back short: a piece of it was left out",
            )
            assertEquals(
                messages.map { it.id }.toSet(),
                restoredMessages.map { it.id }.toSet(),
                "the transcript that came back is not the one that was archived",
            )
        }

    /**
     * The archive of a transcript of one conversation, written by hand.
     */
    private suspend fun longTranscriptArchive(
        name: String,
        owner: UserId,
        messages: List<ChatMessageDto>,
    ): String =
        writeChatArchive(
            directory = fixture.directory(),
            name = name,
            owner = owner,
            payload =
                BackupPayload(
                    schemaVersion = BackupFormat.json_schema_version,
                    chatConversations =
                        listOf(
                            ChatConversationDto(
                                id = "chat-long",
                                createdAt = 1_000L,
                                updatedAt = 2_000L,
                            ),
                        ),
                    chatMessages = messages,
                ),
        )

    /**
     * A message that belongs to [owner] and hangs off [conversationId].
     */
    private fun foreignMessage(
        id: String,
        conversationId: String,
        owner: UserId,
    ): ChatMessageEntity =
        ChatMessageEntity(
            id = id,
            conversationId = conversationId,
            userId = owner.value,
            role = PersistedChatRole.User.name,
            content = "This id belongs to another profile",
            status = ChatMessageStatus.Completed.name,
            position = 100,
            createdAt = 1_100L,
            updatedAt = 1_100L,
        )

    /**
     * A transcript of [count] messages in one conversation.
     *
     * Longer than one batch of ids may be bound in one statement, so the read
     * of the owners has to take more than one piece.
     */
    private fun longTranscript(
        conversationId: String,
        count: Int = 600,
    ): List<ChatMessageDto> =
        (0 until count).map { index ->
            ChatMessageDto(
                id = "m-$index",
                conversationId = conversationId,
                role = if (index % 2 == 0) "user" else "assistant",
                content = "Message $index",
                status = "completed",
                position = index,
                createdAt = 1_000L + index,
                updatedAt = 1_000L + index,
            )
        }
}

/**
 * The dao of the messages, counting how the owners were asked for.
 *
 * The count is the point: a restore that asks the database about one id at
 * a time makes one call per message, and a restore that asks it about a list
 * makes one call per piece of the list. The test says which of the two
 * happened, so a change that brings the one-at-a-time read back is caught.
 */
private class CountingChatMessageDao(private val delegate: ChatMessageDao) : ChatMessageDao by delegate {
    /** How many ids each batch read carried. */
    val batchSizes = mutableListOf<Int>()

    /** The ids that were asked for one at a time. */
    val singleIds = mutableListOf<String>()

    override suspend fun ownersOfMessages(ids: List<String>): List<ChatOwnerRow> {
        batchSizes += ids.size
        return delegate.ownersOfMessages(ids)
    }

    override suspend fun ownerOfMessage(id: String): String? {
        singleIds += id
        return delegate.ownerOfMessage(id)
    }
}
