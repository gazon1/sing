@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.ai.chat

import co.touchlab.kermit.Logger
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.feature.ai.TextGenPort
import com.singularity.todo.feature.ai.chat.persistence.ChatConversation
import com.singularity.todo.feature.ai.chat.persistence.ChatConversationId
import com.singularity.todo.feature.ai.chat.persistence.ChatMessageId
import com.singularity.todo.feature.ai.chat.persistence.ChatMessageRecord
import com.singularity.todo.feature.ai.chat.persistence.ChatMessageStatus
import com.singularity.todo.feature.ai.chat.persistence.PersistedChatRole
import com.singularity.todo.test.fakes.FakeChatConversationRepository
import com.singularity.todo.test.fakes.FakeUnitOfWork
import com.singularity.todo.test.fakes.SequenceIdGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Whether a reply counts as read.
 *
 * The marker is a property of the row, so the question "has the reader seen this
 * reply?" is answered by the transcript and not by anything the screen remembers. That
 * is what makes the count right after a restart as well as while the app runs — and it
 * is what these tests hold: a reply that lands while the reader is somewhere else stays
 * unread, and a reply that lands while they are watching does not.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
class ChatUnreadTest {
    private val log = Logger.withTag("ChatUnreadTest")

    private fun vm(
        scope: CoroutineScope,
        repo: FakeChatConversationRepository,
    ) = ChatViewModel(
        log = log,
        agent = ScriptedTextGen(flowOf(AgentEvent.TextDelta("Hi"), AgentEvent.TurnCompleted)),
        idGen = SequenceIdGenerator(),
        conversationRepository = repo,
        unitOfWork = FakeUnitOfWork(),
        scope = AutoCloseableCoroutineScope(scope.coroutineContext),
    )

    /** A transcript that already holds one reply the reader has not read. */
    private fun repoWithAnUnreadReply(): FakeChatConversationRepository {
        val conversation = ChatConversation(ChatConversationId.fromString("c1"), "u1", 1L, 2L)
        return FakeChatConversationRepository(
            initialConversations = listOf(conversation),
            initialMessages =
                listOf(
                    ChatMessageRecord(
                        id = ChatMessageId.fromString("m1"),
                        conversationId = conversation.id,
                        userId = "u1",
                        role = PersistedChatRole.Assistant,
                        content = "the answer nobody read",
                        status = ChatMessageStatus.Completed,
                        position = 0,
                        createdAt = 1L,
                        updatedAt = 1L,
                        seen = false,
                    ),
                ),
        )
    }

    @Test
    fun `a reply that lands while the reader is away stays unread`() =
        runTest {
            val repo = FakeChatConversationRepository()
            val vm = vm(this, repo)
            advanceUntilIdle()

            vm.onIntent(ChatViewModel.Intent.InputChanged("question"))
            vm.onIntent(ChatViewModel.Intent.Send)
            advanceUntilIdle()

            assertEquals(
                1,
                repo.observeUnreadCount().first(),
                "the answer landed while nobody was looking at it, so it is a reply nobody read",
            )
        }

    @Test
    fun `a reply that lands while the reader is watching is read`() =
        runTest {
            val repo = FakeChatConversationRepository()
            val vm = vm(this, repo)
            advanceUntilIdle()
            vm.onIntent(ChatViewModel.Intent.ReaderHere)

            vm.onIntent(ChatViewModel.Intent.InputChanged("question"))
            vm.onIntent(ChatViewModel.Intent.Send)
            advanceUntilIdle()

            assertEquals(
                0,
                repo.observeUnreadCount().first(),
                "the reader was on the screen when the answer landed, so they have read it",
            )
        }

    @Test
    fun `the reader leaving before the answer lands leaves it unread`() =
        runTest {
            val repo = FakeChatConversationRepository()
            val vm = vm(this, repo)
            advanceUntilIdle()
            vm.onIntent(ChatViewModel.Intent.ReaderHere)
            vm.onIntent(ChatViewModel.Intent.ReaderAway)

            vm.onIntent(ChatViewModel.Intent.InputChanged("question"))
            vm.onIntent(ChatViewModel.Intent.Send)
            advanceUntilIdle()

            assertEquals(
                1,
                repo.observeUnreadCount().first(),
                "the reader walked away before the answer landed, so the answer is unread",
            )
        }

    @Test
    fun `opening the chat marks the replies that were waiting as read`() =
        runTest {
            val repo = repoWithAnUnreadReply()
            val vm = vm(this, repo)
            advanceUntilIdle()
            assertEquals(1, repo.observeUnreadCount().first(), "the reply is waiting to be read")

            vm.onIntent(ChatViewModel.Intent.ReaderHere)
            advanceUntilIdle()

            assertEquals(
                0,
                repo.observeUnreadCount().first(),
                "the reply is on the screen now, so the reader has read it",
            )
        }

    /** A model that answers with the events it is given. */
    private class ScriptedTextGen(private val scripted: Flow<AgentEvent>) : TextGenPort {
        override suspend fun generate(
            prompt: String,
            systemPrompt: String?,
            model: String?,
        ): Result<String> = Result.success("unused")

        override fun streamChat(
            message: String,
            instructions: String,
        ): Flow<AgentEvent> = scripted

        override suspend fun listModels(
            baseUrl: String,
            apiKey: String,
        ): Result<List<String>> = Result.success(emptyList())
    }
}
