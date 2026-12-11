package com.singularity.todo.core.backup

import com.singularity.todo.feature.ai.chat.data.ChatConversationEntity
import com.singularity.todo.feature.ai.chat.data.ChatMessageEntity
import com.singularity.todo.feature.ai.chat.persistence.ChatMessageStatus
import com.singularity.todo.feature.ai.chat.persistence.PersistedChatRole
import kotlinx.serialization.Serializable

// ─── ChatConversationDto / ChatMessageDto (payload v9) ────────────────────────

/**
 * The built-in chat transcript of a payload: the conversations, and the messages
 * that hang off them.
 *
 * ## What the archive carries
 *
 * What the user and the assistant said to each other, in the order they said
 * it: the conversation's id and its timestamps, and for every message its id,
 * its place in the conversation, who wrote it, what it says and how its turn
 * ended.
 *
 * ## What the archive does not carry
 *
 * The owner. Ownership is stamped on the row by the restore, under the profile
 * being restored into — the rule every other kind follows, and the reason a
 * restore of one profile cannot import another's transcript.
 */

@Serializable
data class ChatConversationDto(val id: String, val createdAt: Long, val updatedAt: Long)

@Serializable
data class ChatMessageDto(
    val id: String,
    val conversationId: String,
    /** `user` or `assistant` — who wrote the message. */
    val role: String = "assistant",
    val content: String,
    /** `completed` or `interrupted` — how the turn ended. The archive carries the end of a turn, not its running. */
    val status: String = "completed",
    /** The place of the message in its conversation; the order the transcript reads in. */
    val position: Int,
    val createdAt: Long,
    val updatedAt: Long,
)

fun ChatConversationEntity.toDto(): ChatConversationDto =
    ChatConversationDto(
        id = id,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

fun ChatConversationDto.toEntity(userId: String): ChatConversationEntity =
    ChatConversationEntity(
        id = id,
        userId = userId,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

fun ChatMessageEntity.toDto(): ChatMessageDto =
    ChatMessageDto(
        id = id,
        conversationId = conversationId,
        role = role.wireRole(),
        content = content,
        status = status.wireStatus(),
        position = position,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

fun ChatMessageDto.toEntity(userId: String): ChatMessageEntity =
    ChatMessageEntity(
        id = id,
        conversationId = conversationId,
        userId = userId,
        role = role.readRole(),
        content = content,
        status = status.readStatus(),
        position = position,
        createdAt = createdAt,
        updatedAt = updatedAt,
        // A restored transcript is a transcript the reader has read: the archive
        // carries what was said, not whether it was on the screen when it was said.
        // Restoring it as unread would greet the reader with a badge full of
        // replies nobody is waiting for.
        seen = true,
    )

/**
 * The name the archive gives the role, and the name the row is written under.
 *
 * The two are not the same string on purpose: the archive names a value by a
 * contract, not by the name of the Kotlin constant — the rule the v8 step
 * established for the task's own values.
 *
 * ## The two names are the whole contract
 *
 * A role is either a question or an answer, and a name that is neither is
 * not something this build may guess at: an unknown role read as an answer
 * would put words in the user's mouth that they did not say there. So an
 * unknown name is refused — on the way out as well as on the way in — and the
 * archive is not written rather than written with a role nobody chose.
 */
private fun String.wireRole(): String =
    when (this) {
        PersistedChatRole.User.name -> "user"
        PersistedChatRole.Assistant.name -> "assistant"
        else -> throw BackupPayloadError.UnknownChatRole(this)
    }

internal fun String.readRole(): String =
    when (this) {
        "user" -> PersistedChatRole.User.name
        "assistant" -> PersistedChatRole.Assistant.name
        else -> throw BackupPayloadError.UnknownChatRole(this)
    }

/**
 * The name the archive gives the status, and the name the row is written under.
 *
 * ## The archive carries the end of a turn
 *
 * The archive holds two names: `completed` and `interrupted`. A turn that was
 * still running when the archive was made is a turn that did not finish, and
 * it travels as **interrupted** — a restore must not replay it, or the
 * transcript would show a second answer to a question the user already saw
 * answered.
 *
 * The running state of a generation is not the archive's business: it is the
 * state of the machine that was answering, and the archive says what the
 * transcript is, not what the machine was doing. So the format has no name for
 * it, and the row the archive does not carry comes back interrupted.
 *
 * ## A name this build does not know is refused
 *
 * Both directions are strict, and the same way the role is: a status this
 * build cannot read is not something it may guess at. Reading it as
 * interrupted would hide a corrupted transcript behind a plausible row — and
 * writing it as interrupted would hide a corrupted row behind a plausible
 * archive. So an unknown name is refused on the way out as well as on the way
 * in.
 */
private fun String.wireStatus(): String =
    when (this) {
        ChatMessageStatus.Completed.name -> "completed"
        ChatMessageStatus.Interrupted.name -> "interrupted"
        ChatMessageStatus.InProgress.name -> "interrupted"
        else -> throw BackupPayloadError.UnknownChatStatus(this)
    }

private fun String.readStatus(): String =
    when (this) {
        "completed" -> ChatMessageStatus.Completed.name
        "interrupted" -> ChatMessageStatus.Interrupted.name
        else -> throw BackupPayloadError.UnknownChatStatus(this)
    }
