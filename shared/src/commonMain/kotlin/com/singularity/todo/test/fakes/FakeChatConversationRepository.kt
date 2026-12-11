package com.singularity.todo.test.fakes

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.feature.ai.chat.persistence.ChatConversation
import com.singularity.todo.feature.ai.chat.persistence.ChatConversationId
import com.singularity.todo.feature.ai.chat.persistence.ChatConversationRepository
import com.singularity.todo.feature.ai.chat.persistence.ChatMessageId
import com.singularity.todo.feature.ai.chat.persistence.ChatMessageRecord
import com.singularity.todo.feature.ai.chat.persistence.ChatMessageStatus
import com.singularity.todo.feature.ai.chat.persistence.PersistedChatRole
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

class FakeChatConversationRepository(
    initialConversations: List<ChatConversation> = emptyList(),
    initialMessages: List<ChatMessageRecord> = emptyList(),
    /** Makes reconciliation fail, the way a database that cannot write does. */
    private val failReconciliation: Boolean = false,
) : ChatConversationRepository {
    private val conversations = MutableStateFlow(initialConversations.associateBy { it.id })
    private val messages = MutableStateFlow(initialMessages.associateBy { it.id })

    val insertedMessages: List<ChatMessageRecord>
        get() = messages.value.values.sortedBy { it.position }

    val updatedMessages: MutableList<ChatMessageRecord> = mutableListOf()

    override fun observeLatestConversation(): Flow<ChatConversation?> =
        conversations.map { map ->
            map.values.maxWithOrNull(
                compareBy<ChatConversation> { it.updatedAt }.thenBy { it.createdAt }.thenBy { it.id.value },
            )
        }

    override fun observeMessages(conversationId: ChatConversationId): Flow<List<ChatMessageRecord>> =
        messages.map { map ->
            map.values
                .filter { it.conversationId == conversationId }
                .sortedWith(compareBy<ChatMessageRecord> { it.position }.thenBy { it.createdAt }.thenBy { it.id.value })
        }

    override suspend fun getMessages(conversationId: ChatConversationId): List<ChatMessageRecord> =
        messages.value.values
            .filter { it.conversationId == conversationId }
            .sortedWith(compareBy<ChatMessageRecord> { it.position }.thenBy { it.createdAt }.thenBy { it.id.value })

    override suspend fun createConversation(conversation: ChatConversation): Result<Unit> =
        runCatchingCancellable {
            conversations.update { it + (conversation.id to conversation) }
        }

    override suspend fun insertMessage(message: ChatMessageRecord): Result<Unit> =
        runCatchingCancellable {
            messages.update { current ->
                require(!current.containsKey(message.id)) {
                    "Chat message already exists: ${message.id.value}"
                }
                val positionCollision =
                    current.values.any {
                        it.conversationId == message.conversationId && it.position == message.position
                    }
                require(!positionCollision) {
                    "Chat message position already exists: ${message.conversationId.value}/${message.position}"
                }
                current + (message.id to message)
            }
        }

    override suspend fun updateMessageContent(
        messageId: ChatMessageId,
        conversationId: ChatConversationId,
        content: String,
        status: ChatMessageStatus,
        updatedAt: Long,
    ): Result<Unit> =
        runCatchingCancellable {
            val current = messages.value[messageId] ?: error("Chat message not found: ${messageId.value}")
            require(current.conversationId == conversationId) { "Chat message not found: ${messageId.value}" }
            val updated = current.copy(content = content, status = status, updatedAt = updatedAt)
            messages.update { it + (messageId to updated) }
            updatedMessages += updated
        }

    override suspend fun markInProgressInterrupted(
        conversationId: ChatConversationId,
        updatedAt: Long,
    ): Result<Int> =
        runCatchingCancellable {
            require(!failReconciliation) { "reconciliation is unavailable" }
            var changed = 0
            messages.update { map ->
                map.mapValues { (_, message) ->
                    if (message.conversationId == conversationId && message.status == ChatMessageStatus.InProgress) {
                        changed++
                        val updated = message.copy(status = ChatMessageStatus.Interrupted, updatedAt = updatedAt)
                        updatedMessages += updated
                        updated
                    } else {
                        message
                    }
                }
            }
            changed
        }

    override suspend fun touchConversation(
        conversationId: ChatConversationId,
        updatedAt: Long,
    ): Result<Unit> =
        runCatchingCancellable {
            val current =
                conversations.value[conversationId] ?: error("Chat conversation not found: ${conversationId.value}")
            conversations.update { it + (conversationId to current.copy(updatedAt = updatedAt)) }
        }

    override fun observeUnreadCount(): Flow<Int> =
        messages.map { map ->
            map.values.count {
                it.role == PersistedChatRole.Assistant &&
                    !it.seen &&
                    it.status != ChatMessageStatus.InProgress
            }
        }

    override suspend fun markRepliesSeen(): Result<Int> =
        runCatchingCancellable {
            var changed = 0
            messages.update { map ->
                map.mapValues { (_, message) ->
                    if (
                        message.role == PersistedChatRole.Assistant &&
                        !message.seen &&
                        message.status != ChatMessageStatus.InProgress
                    ) {
                        changed++
                        message.copy(seen = true)
                    } else {
                        message
                    }
                }
            }
            changed
        }
}
