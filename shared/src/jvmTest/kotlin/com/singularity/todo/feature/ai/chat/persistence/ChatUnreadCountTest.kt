@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.ai.chat.persistence

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.ai.chat.data.ChatMessageEntity
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The unread count as the database keeps it.
 *
 * The count is a question about the rows: it is the number of replies that are still
 * marked unseen. This test drives the real repository over the real schema, so the
 * predicates of the two queries are what is under test — a fake would decide them for
 * itself and prove nothing about the database the app reads.
 */
@Tag("slow")
@Tag("slow:data")
class ChatUnreadCountTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()
    private lateinit var db: AppDatabase

    private val owner = UserId("u1")

    @BeforeEach
    fun setUp() {
        db = fixture.database()
    }

    private fun repository(userId: UserId = owner): ChatConversationRepositoryImpl =
        ChatConversationRepositoryImpl(
            conversationDao = db.chatConversationDao(),
            messageDao = db.chatMessageDao(),
            currentUser = FakeProfileAwareCurrentUser(initialUserId = userId),
        )

    /** A conversation owned by the current profile. */
    private suspend fun conversation(repository: ChatConversationRepositoryImpl): ChatConversation {
        val conversation =
            ChatConversation(
                id = ChatConversationId.fromString("c1"),
                userId = owner.value,
                createdAt = 1L,
                updatedAt = 1L,
            )
        repository.createConversation(conversation).getOrThrow()
        return conversation
    }

    /** A reply written into the transcript. */
    private suspend fun reply(
        repository: ChatConversationRepositoryImpl,
        id: String,
        position: Int,
        role: PersistedChatRole = PersistedChatRole.Assistant,
        status: ChatMessageStatus = ChatMessageStatus.Completed,
        seen: Boolean = false,
    ) {
        repository
            .insertMessage(
                ChatMessageRecord(
                    id = ChatMessageId.fromString(id),
                    conversationId = ChatConversationId.fromString("c1"),
                    userId = owner.value,
                    role = role,
                    content = "text",
                    status = status,
                    position = position,
                    createdAt = position.toLong(),
                    updatedAt = position.toLong(),
                    seen = seen,
                ),
            ).getOrThrow()
    }

    @Test
    fun `a reply nobody read is counted`() =
        runTest {
            val repository = repository()
            conversation(repository)
            reply(repository, "m1", position = 0)

            assertEquals(1, repository.observeUnreadCount().first())
        }

    @Test
    fun `a reply the reader has read is not counted`() =
        runTest {
            val repository = repository()
            conversation(repository)
            reply(repository, "m1", position = 0, seen = true)

            assertEquals(0, repository.observeUnreadCount().first())
        }

    @Test
    fun `the question the reader asked is not counted`() =
        runTest {
            val repository = repository()
            conversation(repository)
            reply(repository, "m1", position = 0, role = PersistedChatRole.User, seen = false)

            assertEquals(0, repository.observeUnreadCount().first())
        }

    @Test
    fun `a reply that is still being written is not counted`() =
        runTest {
            val repository = repository()
            conversation(repository)
            reply(repository, "m1", position = 0, status = ChatMessageStatus.InProgress)

            assertEquals(0, repository.observeUnreadCount().first())
        }

    @Test
    fun `marking the replies seen clears the count and says how many it touched`() =
        runTest {
            val repository = repository()
            conversation(repository)
            reply(repository, "m1", position = 0)
            reply(repository, "m2", position = 1)

            assertEquals(2, repository.markRepliesSeen().getOrThrow())
            assertEquals(0, repository.observeUnreadCount().first())
            assertEquals(
                0,
                repository.markRepliesSeen().getOrThrow(),
                "nothing is left to mark, and a second call must say so",
            )
        }

    @Test
    fun `a reply that is still being written is left alone when the replies are marked seen`() =
        runTest {
            val repository = repository()
            conversation(repository)
            reply(repository, "m1", position = 0)
            reply(repository, "m2", position = 1, status = ChatMessageStatus.InProgress)

            assertEquals(1, repository.markRepliesSeen().getOrThrow())
            assertEquals(
                0,
                repository.observeUnreadCount().first(),
                "the reply that is still being written was not read, so it is not counted either",
            )
        }

    @Test
    fun `the reply of another profile is neither counted nor marked`() =
        runTest {
            val repository = repository()
            conversation(repository)
            // A row of another profile, written straight into the table: the repository
            // stamps the owner of every row it writes, so the only way to have one is to
            // put it there.
            db.chatMessageDao().insertMessage(
                ChatMessageEntity(
                    id = "other",
                    conversationId = "c1",
                    userId = "u2",
                    role = PersistedChatRole.Assistant.name,
                    content = "text",
                    status = ChatMessageStatus.Completed.name,
                    position = 5,
                    createdAt = 5L,
                    updatedAt = 5L,
                    seen = false,
                ),
            )

            assertEquals(0, repository.observeUnreadCount().first())
            assertEquals(0, repository.markRepliesSeen().getOrThrow())
            val stillUnseen =
                db.chatMessageDao().listAllForUser("u2").single { it.id == "other" }
            assertEquals(false, stillUnseen.seen, "another profile's reply must not be marked")
        }
}
