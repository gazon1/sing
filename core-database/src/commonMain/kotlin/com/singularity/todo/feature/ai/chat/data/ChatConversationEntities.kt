package com.singularity.todo.feature.ai.chat.data

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * One built-in chat conversation.
 *
 * Conversations are scoped by [userId] (profile-scoped user id) so profile
 * switching cannot leak transcript rows across profiles.
 */
@Entity(
    tableName = "chat_conversations",
    indices = [
        Index("user_id"),
        Index(value = ["user_id", "updated_at"]),
    ],
)
data class ChatConversationEntity(
    @PrimaryKey val id: String,
    @ColumnInfo("user_id") val userId: String,
    @ColumnInfo("created_at") val createdAt: Long,
    @ColumnInfo("updated_at") val updatedAt: Long,
)

/**
 * One message in a built-in chat conversation.
 *
 * [position] provides deterministic ordering and is unique per conversation.
 * [status] stores the assistant lifecycle: InProgress, Completed, Interrupted.
 * User messages are stored as Completed.
 *
 * [seen] says whether the reader has seen this reply. It is the marker the
 * unread count is built from: a reply the reader walked away from stays
 * unseen, and the row itself says so — the count is a question about the
 * messages, not a number kept somewhere else.
 */
@Entity(
    tableName = "chat_messages",
    foreignKeys = [
        ForeignKey(
            entity = ChatConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("conversation_id"),
        Index("user_id"),
        Index(value = ["conversation_id", "position"], unique = true),
        Index(value = ["conversation_id", "status"]),
    ],
)
data class ChatMessageEntity(
    @PrimaryKey val id: String,
    @ColumnInfo("conversation_id") val conversationId: String,
    @ColumnInfo("user_id") val userId: String,
    @ColumnInfo("role") val role: String,
    @ColumnInfo("content") val content: String,
    @ColumnInfo("status") val status: String,
    @ColumnInfo("position") val position: Int,
    @ColumnInfo("created_at") val createdAt: Long,
    @ColumnInfo("updated_at") val updatedAt: Long,
    /**
     * Whether the reader has seen this reply.
     *
     * The column's SQL default is 1 — *seen* — because the only rows that take
     * the default are the rows an upgrade adds to a transcript that was already
     * read: a reply that existed before the marker existed is a reply the reader
     * has read. Every row the app writes states the marker itself.
     */
    @ColumnInfo(name = "seen", defaultValue = "1") val seen: Boolean = true,
)

/**
 * The owner of a chat row, with the id of the row it owns.
 *
 * The two batch reads answer "who owns this id" for a whole list of ids at
 * once, and they answer it in the shape the caller wants: a row per id, so
 * the answer can be paired with the id it was asked about.
 */
data class ChatOwnerRow(
    val id: String,
    @ColumnInfo("user_id") val userId: String,
)

@Dao
interface ChatConversationDao {
    @Upsert
    suspend fun upsertConversation(entity: ChatConversationEntity)

    @Query(
        """
        SELECT * FROM chat_conversations
        WHERE user_id = :userId
        ORDER BY updated_at DESC, created_at DESC
        LIMIT 1
        """,
    )
    fun observeLatestForUser(userId: String): Flow<ChatConversationEntity?>

    @Query("SELECT * FROM chat_conversations WHERE id = :id AND user_id = :userId LIMIT 1")
    suspend fun getByIdForUser(
        id: String,
        userId: String,
    ): ChatConversationEntity?

    /**
     * The profile that owns the conversation with this id — whoever owns it.
     *
     * The id is the table's primary key on its own, so the id alone does not
     * say whose row this is: it is unique in the table, and it says nothing
     * about the owner. Two profiles cannot hold a conversation under one id —
     * but an id that comes from an archive can stand where a row of another
     * profile stands, and a restore has to know whose row that is before it
     * writes over it. The owner is what a restore has to look at, and it is
     * the one question a scoped read cannot answer — the question here is
     * precisely "whose row is this", so the read crosses the profile on
     * purpose and returns nothing but the owner's id.
     */
    @Query("SELECT user_id FROM chat_conversations WHERE id = :id LIMIT 1")
    suspend fun ownerOfConversation(id: String): String?

    /**
     * The profiles that own the conversations with these ids — whoever owns them.
     *
     * The same question as [ownerOfConversation], asked of a whole list at
     * once: a restore that asked it id by id asked the database once per row of
     * the transcript, and a long transcript is thousands of questions about
     * one thing. The rows that are not there are not in the answer — an id
     * that is free belongs to nobody.
     *
     * The list is bound as parameters, and SQLite has a limit on how many a
     * statement may bind: the caller reads the ids in batches.
     */
    @Query("SELECT id, user_id FROM chat_conversations WHERE id IN (:ids)")
    suspend fun ownersOfConversations(ids: List<String>): List<ChatOwnerRow>

    /**
     * Writes the conversation's own fields, under the profile that owns it.
     *
     * The statement is scoped on purpose: a conversation of another profile
     * that stands under this id is not touched, and the write says so by
     * changing no row.
     */
    @Query(
        """
        UPDATE chat_conversations
        SET created_at = :createdAt, updated_at = :updatedAt
        WHERE id = :id AND user_id = :userId
        """,
    )
    suspend fun updateForUser(
        id: String,
        userId: String,
        createdAt: Long,
        updatedAt: Long,
    ): Int

    /**
     * Inserts the conversation unless the id is taken.
     *
     * The insert is ignored rather than replacing the row that stands in the
     * way: a conversation of another profile must not be moved to this one by
     * a restore, and the caller has to hear about it rather than see a row
     * that says it was written.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: ChatConversationEntity): Long

    @Query(
        """
        UPDATE chat_conversations
        SET updated_at = :updatedAt
        WHERE id = :id AND user_id = :userId
        """,
    )
    suspend fun touchForUser(
        id: String,
        userId: String,
        updatedAt: Long,
    ): Int

    @Query("SELECT * FROM chat_conversations WHERE user_id = :userId ORDER BY updated_at DESC, created_at DESC")
    suspend fun listAllForUser(userId: String): List<ChatConversationEntity>

    /** Takes one conversation out, under the profile that owns it. */
    @Query("DELETE FROM chat_conversations WHERE id = :id AND user_id = :userId")
    suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int

    @Query("DELETE FROM chat_conversations WHERE user_id = :userId")
    suspend fun deleteAllForUser(userId: String): Int

    /**
     * The profile that owns a message of this conversation that is not this
     * profile's own — whoever owns it.
     *
     * The messages table carries a foreign key to the conversation, and that
     * key checks the id and not the owner: a message of another profile can
     * hang off a conversation of this one. Deleting that conversation takes
     * that message with it — the key cascades — so whoever takes a
     * conversation out has to know first whether a word of another profile
     * hangs off it.
     *
     * The question is asked of the conversation, so it belongs to the
     * conversation's own dao: it is what the conversation carries, not what
     * the message table is.
     */
    @Query(
        """
        SELECT user_id FROM chat_messages
        WHERE conversation_id = :conversationId AND user_id != :userId
        LIMIT 1
        """,
    )
    suspend fun ownerOfForeignMessageInConversation(
        conversationId: String,
        userId: String,
    ): String?
}

@Dao
// The DAO of the transcript: the reads the chat asks of it and the reads the
// backup asks of it — the second set came with the archive's own transcript,
// and both are questions about the same rows.
@Suppress("TooManyFunctions")
interface ChatMessageDao {
    /**
     * Inserts a chat message, failing when a row with the same id already exists.
     *
     * A message is an append-only fact of its conversation, not an upsert target: a collided
     * identifier has to fail the turn that tried to record it, so the transaction around the
     * turn can refuse the turn instead of silently overwriting a row that is already history.
     */
    @Insert(onConflict = OnConflictStrategy.FAIL)
    suspend fun insertMessage(entity: ChatMessageEntity)

    /**
     * The profile that owns the message with this id — whoever owns it.
     *
     * The same reason as [ChatConversationDao.ownerOfConversation]: the id is
     * the primary key on its own, so it does not say whose row this is — and
     * an id that comes from an archive can stand where a row of another
     * profile stands. A restore has to know before it writes.
     */
    @Query("SELECT user_id FROM chat_messages WHERE id = :id LIMIT 1")
    suspend fun ownerOfMessage(id: String): String?

    /**
     * The profiles that own the messages with these ids — whoever owns them.
     *
     * The same question as [ownerOfMessage], asked of a whole list at once,
     * for the same reason: a restore that checks the ownership of a long
     * transcript id by id asks the database once per message.
     */
    @Query("SELECT id, user_id FROM chat_messages WHERE id IN (:ids)")
    suspend fun ownersOfMessages(ids: List<String>): List<ChatOwnerRow>

    /**
     * The profile that owns the message standing at this place in the
     * conversation — whoever owns it.
     *
     * The place is unique per conversation, so a message written there has to
     * give way. Which message that is — and whose it is — is what a restore
     * has to know before it takes it out.
     */
    @Query(
        """
        SELECT user_id FROM chat_messages
        WHERE conversation_id = :conversationId AND position = :position
        LIMIT 1
        """,
    )
    suspend fun ownerAtPosition(
        conversationId: String,
        position: Int,
    ): String?

    /**
     * Takes the message standing at this place in the conversation out — under
     * the profile that owns it.
     *
     * The place is unique per conversation, so the row in the way has to give
     * way; the scope is what keeps the row of another profile out of it.
     */
    @Query(
        """
        DELETE FROM chat_messages
        WHERE conversation_id = :conversationId AND position = :position AND user_id = :userId
        """,
    )
    suspend fun deleteAtPositionForUser(
        conversationId: String,
        position: Int,
        userId: String,
    ): Int

    /**
     * Inserts the message unless its id or its place in the conversation is
     * taken.
     *
     * The insert is ignored rather than replacing the row that stands in the
     * way: a message of another profile must not be taken over by a restore,
     * and the caller has to hear about it rather than see a row that says it
     * was written.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: ChatMessageEntity): Long

    @Query(
        """
        SELECT * FROM chat_messages
        WHERE conversation_id = :conversationId AND user_id = :userId
        ORDER BY position ASC, created_at ASC, id ASC
        """,
    )
    fun observeByConversationForUser(
        conversationId: String,
        userId: String,
    ): Flow<List<ChatMessageEntity>>

    @Query(
        """
        SELECT * FROM chat_messages
        WHERE conversation_id = :conversationId AND user_id = :userId
        ORDER BY position ASC, created_at ASC, id ASC
        """,
    )
    suspend fun listByConversationForUser(
        conversationId: String,
        userId: String,
    ): List<ChatMessageEntity>

    @Query(
        """
        SELECT COALESCE(MAX(position), -1)
        FROM chat_messages
        WHERE conversation_id = :conversationId AND user_id = :userId
        """,
    )
    suspend fun maxPositionForUser(
        conversationId: String,
        userId: String,
    ): Int

    @Query(
        """
        UPDATE chat_messages
        SET content = :content, status = :status, updated_at = :updatedAt
        WHERE id = :id AND conversation_id = :conversationId AND user_id = :userId
        """,
    )
    suspend fun updateContentForUser(
        id: String,
        conversationId: String,
        userId: String,
        content: String,
        status: String,
        updatedAt: Long,
    ): Int

    @Query(
        """
        UPDATE chat_messages
        SET status = :status, updated_at = :updatedAt
        WHERE conversation_id = :conversationId AND user_id = :userId AND status = :inProgressStatus
        """,
    )
    suspend fun markInProgressForUser(
        conversationId: String,
        userId: String,
        inProgressStatus: String,
        status: String,
        updatedAt: Long,
    ): Int

    /**
     * The number of replies of this profile the reader has not seen.
     *
     * The count is asked of the rows themselves: a reply that arrived while the
     * reader was somewhere else is a row that is still marked unseen, and the
     * number of such rows is the number of unread replies. A reply that is still
     * being written is not counted: it has not arrived yet, and a reply that is
     * still being written is not something the reader is waiting for.
     */
    @Query(
        """
        SELECT COUNT(*) FROM chat_messages
        WHERE user_id = :userId AND role = :assistantRole AND seen = 0 AND status != :inProgressStatus
        """,
    )
    fun observeUnseenCountForUser(
        userId: String,
        assistantRole: String,
        inProgressStatus: String,
    ): Flow<Int>

    /**
     * Marks the replies of this profile as seen, and says how many rows it touched.
     *
     * A reply that is still being written is left alone: the reader has not seen
     * its text yet, and a marker that claimed otherwise would make the reply that
     * lands after the reader walked away look like one they had read.
     */
    @Query(
        """
        UPDATE chat_messages
        SET seen = 1
        WHERE user_id = :userId AND role = :assistantRole AND seen = 0 AND status != :inProgressStatus
        """,
    )
    suspend fun markSeenForUser(
        userId: String,
        assistantRole: String,
        inProgressStatus: String,
    ): Int

    @Query(
        """
        SELECT * FROM chat_messages
        WHERE user_id = :userId
        ORDER BY conversation_id ASC, position ASC, created_at ASC, id ASC
        """,
    )
    suspend fun listAllForUser(userId: String): List<ChatMessageEntity>

    @Query("DELETE FROM chat_messages WHERE user_id = :userId")
    suspend fun deleteAllForUser(userId: String): Int

    /** Takes one message out, under the profile that owns it. */
    @Query("DELETE FROM chat_messages WHERE id = :id AND user_id = :userId")
    suspend fun deleteForUser(
        id: String,
        userId: String,
    ): Int
}
