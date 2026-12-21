package com.singularity.todo.core.backup

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.test.fakes.FakeTasksSettingsRepository
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The payload that cannot be written.
 *
 * ## What this is about
 *
 * The transcript of a conversation holds one row per id and one message per
 * place. A payload that breaks that rule cannot be written: the importer
 * resolves such a collision by taking the row that stands in the way out, so
 * the second message would delete the first and the restore would succeed
 * without saying that a message of the archive was lost on the way in. The
 * unique index does not catch it — the row was taken out before the next one
 * was written, so the constraint holds and the archive's words are gone.
 *
 * So the payload is checked before the first row of it is written, and refused
 * rather than repaired. The refusal has a reason of its own: a damaged archive
 * and a foreign row are two different things, and the person restoring has to
 * be able to tell them apart.
 *
 * The check is over one payload at a time. The same id in two payloads of one
 * chain is a change, not a contradiction — and a chain that changes a row has
 * to restore.
 */
@Tag("slow")
@Tag("slow:data")
class BackupChatPayloadTest {
    private val fixtureLazy = lazy { DatabaseTestFixture.onDisk() }
    private val fixture: DatabaseTestFixture by fixtureLazy

    private val targetDbLazy = lazy { fixture.database("chat-payload-target") }
    private val targetDb: AppDatabase by targetDbLazy

    private val repairSettings = FakeTasksSettingsRepository()

    private val owner = UserId("chat-user")

    @AfterTest
    fun tearDown() {
        if (fixtureLazy.isInitialized()) fixture.close()
    }

    /**
     * A payload that carries the same message twice is refused.
     *
     * Two messages under one id cannot both be written: the second takes the
     * place of the first, the first is deleted, and the restore succeeds
     * without saying that a message of the archive was lost on the way in.
     * So the archive is refused before the first row of it is written.
     */
    @Test
    fun `a payload that carries the same message twice is refused`() =
        runTest {
            val archive =
                writeChatArchive(
                    directory = fixture.directory(),
                    name = "duplicate-message.zip",
                    owner = owner,
                    payload =
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
                            tasks = listOf(TaskDto(id = "task-1", title = "A task", createdAt = 1L, updatedAt = 1L)),
                            chatConversations =
                                listOf(
                                    ChatConversationDto(id = "chat-1", createdAt = 1_000L, updatedAt = 2_000L),
                                ),
                            chatMessages =
                                listOf(
                                    ChatMessageDto(
                                        id = "chat-msg-1",
                                        conversationId = "chat-1",
                                        role = "user",
                                        content = "First",
                                        status = "completed",
                                        position = 0,
                                        createdAt = 1_100L,
                                        updatedAt = 1_100L,
                                    ),
                                    ChatMessageDto(
                                        id = "chat-msg-1",
                                        conversationId = "chat-1",
                                        role = "assistant",
                                        content = "Second",
                                        status = "completed",
                                        position = 1,
                                        createdAt = 1_200L,
                                        updatedAt = 1_200L,
                                    ),
                                ),
                        ),
                )

            val restored = import(archive)
            val failure = restored.exceptionOrNull()
            assertIs<BackupPayloadError.InvalidChatTranscript>(
                failure,
                "the archive carries one message twice and must be refused: $failure",
            )
            assertTrue(
                targetDb.taskDao().listAllForUser(owner.value).isEmpty(),
                "the refused archive left the task it had written behind",
            )
            assertTrue(
                targetDb.chatConversationDao().listAllForUser(owner.value).isEmpty(),
                "the refused archive left a conversation behind",
            )
            assertTrue(
                targetDb.chatMessageDao().listAllForUser(owner.value).isEmpty(),
                "the refused archive left a message behind",
            )
        }

    /**
     * A payload that carries two messages at the same place is refused.
     *
     * The place of a message in its conversation is unique, and the importer
     * resolves the collision by taking the message that stands there out — so
     * the second message would delete the first, and the restore would succeed
     * without saying that a message of the archive was lost.
     */
    @Test
    fun `a payload that carries two messages at the same place is refused`() =
        runTest {
            val archive =
                writeChatArchive(
                    directory = fixture.directory(),
                    name = "duplicate-position.zip",
                    owner = owner,
                    payload =
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
                            chatConversations =
                                listOf(
                                    ChatConversationDto(id = "chat-1", createdAt = 1_000L, updatedAt = 2_000L),
                                ),
                            chatMessages =
                                listOf(
                                    ChatMessageDto(
                                        id = "chat-msg-1",
                                        conversationId = "chat-1",
                                        role = "user",
                                        content = "First",
                                        status = "completed",
                                        position = 0,
                                        createdAt = 1_100L,
                                        updatedAt = 1_100L,
                                    ),
                                    ChatMessageDto(
                                        id = "chat-msg-2",
                                        conversationId = "chat-1",
                                        role = "assistant",
                                        content = "Second",
                                        status = "completed",
                                        position = 0,
                                        createdAt = 1_200L,
                                        updatedAt = 1_200L,
                                    ),
                                ),
                        ),
                )

            val restored = import(archive)
            val failure = restored.exceptionOrNull()
            assertIs<BackupPayloadError.InvalidChatTranscript>(
                failure,
                "the archive carries two messages at one place and must be refused: $failure",
            )
            assertTrue(
                targetDb.chatMessageDao().listAllForUser(owner.value).isEmpty(),
                "the refused archive left a message behind",
            )
        }

    /**
     * A payload that carries the same conversation twice is refused.
     *
     * Two conversations under one id cannot both be written either, and the
     * transcript of the second would silently replace the transcript of the
     * first.
     */
    @Test
    fun `a payload that carries the same conversation twice is refused`() =
        runTest {
            val archive =
                writeChatArchive(
                    directory = fixture.directory(),
                    name = "duplicate-conversation.zip",
                    owner = owner,
                    payload =
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
                            chatConversations =
                                listOf(
                                    ChatConversationDto(id = "chat-1", createdAt = 1_000L, updatedAt = 2_000L),
                                    ChatConversationDto(id = "chat-1", createdAt = 3_000L, updatedAt = 4_000L),
                                ),
                        ),
                )

            val restored = import(archive)
            val failure = restored.exceptionOrNull()
            assertIs<BackupPayloadError.InvalidChatTranscript>(
                failure,
                "the archive carries one conversation twice and must be refused: $failure",
            )
            assertTrue(
                targetDb.chatConversationDao().listAllForUser(owner.value).isEmpty(),
                "the refused archive left a conversation behind",
            )
        }

    /**
     * A role this build does not know is refused.
     *
     * A role is either a question or an answer, and a name that is neither is
     * not something a restore may guess at: read as an answer, it would put
     * words in the user's mouth that they did not say there. So the archive is
     * refused, and nothing of it is written.
     */
    @Test
    fun `a role this build does not know is refused`() =
        runTest {
            val archive =
                writeChatArchive(
                    directory = fixture.directory(),
                    name = "unknown-role.zip",
                    owner = owner,
                    payload =
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
                            chatConversations =
                                listOf(
                                    ChatConversationDto(id = "chat-1", createdAt = 1_000L, updatedAt = 2_000L),
                                ),
                            chatMessages =
                                listOf(
                                    ChatMessageDto(
                                        id = "chat-msg-1",
                                        conversationId = "chat-1",
                                        role = "narrator",
                                        content = "Once upon a time",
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
            assertIs<BackupPayloadError.UnknownChatRole>(
                failure,
                "the archive must be refused, not read as an answer: $failure",
            )
            assertTrue(
                targetDb.chatMessageDao().listAllForUser(owner.value).isEmpty(),
                "the refused archive left a transcript behind",
            )
        }

    /**
     * A message that hangs off a conversation nobody holds is refused.
     *
     * The message names a conversation the archive does not carry and the
     * account does not hold either: there is nothing for it to hang off, and
     * a transcript that does not hang together is not one this build may
     * guess its way into.
     */
    @Test
    fun `a message that hangs off a conversation nobody holds is refused`() =
        runTest {
            val archive =
                writeChatArchive(
                    directory = fixture.directory(),
                    name = "missing-conversation.zip",
                    owner = owner,
                    payload =
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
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
                "the message has nothing to hang off and the archive must be refused: $failure",
            )
            assertTrue(
                targetDb.chatMessageDao().listAllForUser(owner.value).isEmpty(),
                "the refused archive left a message behind",
            )
        }

    /** The restore of [sourcePath] into the target database. */
    private suspend fun import(sourcePath: String): Result<RestoreResult> =
        chatImport(
            db = targetDb,
            directory = fixture.directory(),
            sourcePath = sourcePath,
            targetUserId = owner,
            settings = repairSettings,
        )
}
