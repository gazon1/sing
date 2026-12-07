package com.singularity.todo.core.backup

import com.singularity.todo.feature.ai.chat.data.ChatMessageEntity
import com.singularity.todo.feature.ai.chat.persistence.ChatMessageStatus
import com.singularity.todo.feature.ai.chat.persistence.PersistedChatRole
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The names the archive gives the transcript's values.
 *
 * ## What this is about
 *
 * The archive names a value by a contract, not by the name of the Kotlin
 * constant — the rule the v8 step established for the task's own values. The
 * two names are therefore different strings, and the round trip has to hold:
 * what the archive writes is what the archive reads back.
 *
 * The role is the strict one. A role is either a question or an answer, and a
 * name that is neither is not something a build may guess at: read as an
 * answer, it would put words in the user's mouth that they did not say there.
 * So an unknown role is refused, on the way out as well as on the way in.
 *
 * The status is strict too, and says less. The archive carries the end of a
 * turn and nothing else: a turn that was still running travels as a turn that
 * did not finish, because a restore that replayed it would put a second answer
 * under a question the user had already seen answered. The running state of a
 * generation is not the archive's business — it is the state of the machine
 * that was answering — so the format has no name for it, and a name the
 * format does not carry is refused rather than read.
 */
@Tag("fast")
class BackupChatWireFormatTest {
    @Test
    fun `the role travels as the archive names it`() {
        assertEquals("user", entity(role = PersistedChatRole.User.name).toDto().role)
        assertEquals("assistant", entity(role = PersistedChatRole.Assistant.name).toDto().role)
    }

    @Test
    fun `a role the archive names is read back as it was`() {
        assertEquals(
            PersistedChatRole.User.name,
            dto(role = "user").toEntity("profile").role,
        )
        assertEquals(
            PersistedChatRole.Assistant.name,
            dto(role = "assistant").toEntity("profile").role,
        )
    }

    @Test
    fun `a role this build does not know is refused on the way out`() {
        val failure =
            assertFailsWith<BackupPayloadError.UnknownChatRole> {
                entity(role = "narrator").toDto()
            }
        assertEquals("narrator", failure.role)
    }

    @Test
    fun `a role this build does not know is refused on the way in`() {
        val failure =
            assertFailsWith<BackupPayloadError.UnknownChatRole> {
                dto(role = "narrator").toEntity("profile")
            }
        assertEquals("narrator", failure.role)
    }

    @Test
    fun `the status travels as the archive names it`() {
        assertEquals("completed", entity(status = ChatMessageStatus.Completed.name).toDto().status)
        assertEquals("interrupted", entity(status = ChatMessageStatus.Interrupted.name).toDto().status)
        assertEquals(
            "interrupted",
            entity(status = ChatMessageStatus.InProgress.name).toDto().status,
            "a turn that was still running travels as a turn that did not finish — the archive " +
                "carries the end of a turn, not the state of the machine that was answering",
        )
    }

    @Test
    fun `a status the archive names is read back as it was`() {
        assertEquals(
            ChatMessageStatus.Completed.name,
            dto(status = "completed").toEntity("profile").status,
        )
        assertEquals(
            ChatMessageStatus.Interrupted.name,
            dto(status = "interrupted").toEntity("profile").status,
        )
    }

    @Test
    fun `a status this build does not know is refused on the way out`() {
        assertEquals(
            "narrator",
            assertFailsWith<BackupPayloadError.UnknownChatStatus> {
                entity(status = "narrator").toDto()
            }.status,
        )
    }

    @Test
    fun `a status this build does not know is refused on the way in`() {
        assertEquals(
            "running",
            assertFailsWith<BackupPayloadError.UnknownChatStatus> {
                dto(status = "running").toEntity("profile")
            }.status,
        )
    }

    @Test
    fun `a status the archive does not carry is refused on the way in`() {
        assertEquals(
            "in_progress",
            assertFailsWith<BackupPayloadError.UnknownChatStatus> {
                dto(status = "in_progress").toEntity("profile")
            }.status,
            "the archive carries the end of a turn and nothing else: a name of the running state " +
                "is not a name this build reads",
        )
    }

    /** The row the archive reads its values from. */
    private fun entity(
        role: String = PersistedChatRole.Assistant.name,
        status: String = ChatMessageStatus.Completed.name,
    ) = ChatMessageEntity(
        id = "chat-msg-1",
        conversationId = "chat-1",
        userId = "profile",
        role = role,
        content = "Like this.",
        status = status,
        position = 0,
        createdAt = 1L,
        updatedAt = 1L,
    )

    /** The archive's own row. */
    private fun dto(
        role: String = "assistant",
        status: String = "completed",
    ) = ChatMessageDto(
        id = "chat-msg-1",
        conversationId = "chat-1",
        role = role,
        content = "Like this.",
        status = status,
        position = 0,
        createdAt = 1L,
        updatedAt = 1L,
    )
}
