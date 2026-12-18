package com.singularity.todo.core.backup

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.feature.ai.chat.data.ChatConversationEntity
import com.singularity.todo.feature.ai.chat.data.ChatMessageEntity
import com.singularity.todo.feature.ai.chat.persistence.ChatMessageStatus
import com.singularity.todo.test.fakes.FakeTasksSettingsRepository
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A chain that takes a conversation out.
 *
 * ## What this is about
 *
 * The messages hang off the conversation by a foreign key, and that key
 * carries a cascade: taking the conversation out takes its messages with it.
 * The key checks the id and not the owner, so a message of another profile
 * that hangs off the conversation goes with it — and the words of another
 * profile are taken away by a restore that was only asked to take a
 * conversation out.
 *
 * So the restore looks before it takes the conversation out, and refuses when
 * another profile has a message in it. The refusal happens inside the
 * transaction of the restore, so the account is left as it was.
 */
@Tag("slow")
@Tag("slow:data")
class BackupChatRemovalTest {
    private val fixtureLazy = lazy { DatabaseTestFixture.onDisk() }
    private val fixture: DatabaseTestFixture by fixtureLazy

    private val targetDbLazy = lazy { fixture.database("chat-removal-target") }
    private val targetDb: AppDatabase by targetDbLazy

    private val repairSettings = FakeTasksSettingsRepository()

    private val owner = UserId("chat-user")
    private val other = UserId("other-user")

    @AfterTest
    fun tearDown() {
        if (fixtureLazy.isInitialized()) fixture.close()
    }

    /**
     * A chain that removes a conversation with another profile's message in it
     * refuses.
     *
     * The conversation belongs to this profile and the message does not. The
     * key cascades, so taking the conversation out would take the message of
     * the other profile with it. The restore refuses instead, and the account
     * is left as it was.
     */
    @Test
    fun `a chain that removes a conversation with another profile's message in it refuses`() =
        runTest {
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
                    id = "other-msg",
                    conversationId = "chat-1",
                    userId = other.value,
                    role = "user",
                    content = "Words of another profile",
                    status = ChatMessageStatus.Completed.name,
                    position = 0,
                    createdAt = 1_100L,
                    updatedAt = 1_100L,
                ),
            )

            val archive =
                writeChatArchive(
                    directory = fixture.directory(),
                    name = "removal.zip",
                    owner = owner,
                    payload =
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
                            chatConversations =
                                listOf(
                                    ChatConversationDto(id = "chat-1", createdAt = 1_000L, updatedAt = 2_000L),
                                ),
                        ),
                )

            val restored =
                import(
                    archive,
                    entries =
                        listOf(
                            delta(
                                BackupPayload(
                                    schemaVersion = BackupFormat.json_schema_version,
                                    removals = mapOf(BackupEntityKind.CHAT_CONVERSATIONS to listOf("chat-1")),
                                ),
                            ),
                        ),
                )
            val failure = restored.exceptionOrNull()
            assertIs<BackupPayloadError.ForeignProfileOwnership>(
                failure,
                "the chain must refuse to take the other profile's message away: $failure",
            )
            assertTrue(
                targetDb.chatConversationDao().getByIdForUser("chat-1", owner.value) != null,
                "the refused restore took the conversation out",
            )
            assertTrue(
                targetDb.chatMessageDao().listAllForUser(other.value).isNotEmpty(),
                "the refused restore took another profile's message away",
            )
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
    private fun delta(payload: BackupPayload): ByteArray =
        StableJson
            .encodeToString(
                BackupDelta.serializer(),
                BackupDelta(schemaVersion = BackupFormat.json_schema_version, cursor = 0L, payload = payload),
            ).encodeToByteArray()
}
