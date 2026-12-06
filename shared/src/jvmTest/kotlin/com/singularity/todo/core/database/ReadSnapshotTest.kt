package com.singularity.todo.core.database

import com.singularity.todo.feature.ai.chat.data.ChatConversationEntity
import com.singularity.todo.feature.ai.chat.data.ChatMessageEntity
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The reads of one snapshot see one state of the database.
 *
 * ## What is in here
 *
 * A snapshot is only worth anything if the reads inside it see the same state
 * of the database. That is not a promise of the API — it is a promise of the
 * implementation, and it has to be checked against a real database: a fake
 * that runs the block proves nothing about the transaction.
 *
 * So the test writes to the database from another connection while the
 * snapshot is open, and asks the snapshot what it sees.
 */
@Tag("slow")
@Tag("slow:data")
class ReadSnapshotTest {
    private val fixtureLazy = lazy { DatabaseTestFixture.onDisk() }
    private val fixture: DatabaseTestFixture by fixtureLazy

    @AfterTest
    fun tearDown() {
        if (fixtureLazy.isInitialized()) fixture.close()
    }

    /**
     * A row written while the snapshot is open is not in the snapshot.
     *
     * The first read opens the snapshot, and the write of the other connection
     * happens after it — so the row is in the database and not in the snapshot,
     * and the second read says so.
     *
     * The two reads are of two different tables, through two different daos:
     * the point of the port is that the two tables of the transcript are read
     * together, and a test that read one table twice would say nothing about
     * that. The other connection writes a conversation *and* a message that
     * hangs off it, so the snapshot is asked about both.
     */
    @Test
    fun `a row written while the snapshot is open is not in the snapshot`() =
        runTest {
            val db = fixture.database("snapshot")
            val other = fixture.anotherInstance("snapshot")

            RoomReadSnapshot(db).read {
                assertTrue(
                    db.chatConversationDao().listAllForUser("snapshot-user").isEmpty(),
                    "the snapshot was not empty to begin with",
                )
                other.chatConversationDao().upsertConversation(
                    ChatConversationEntity(
                        id = "chat-1",
                        userId = "snapshot-user",
                        createdAt = 1_000L,
                        updatedAt = 1_000L,
                    ),
                )
                other.chatMessageDao().insertMessage(
                    ChatMessageEntity(
                        id = "msg-1",
                        conversationId = "chat-1",
                        userId = "snapshot-user",
                        role = "user",
                        content = "A word",
                        status = "Completed",
                        position = 0,
                        createdAt = 1_100L,
                        updatedAt = 1_100L,
                    ),
                )
                assertTrue(
                    db.chatConversationDao().listAllForUser("snapshot-user").isEmpty(),
                    "the snapshot saw the row the other connection wrote",
                )
                assertTrue(
                    db.chatMessageDao().listAllForUser("snapshot-user").isEmpty(),
                    "the snapshot saw the message the other connection wrote — the two tables " +
                        "were not read in one state of the database",
                )
            }

            // Outside the snapshot the row is there: the write did land.
            assertTrue(
                db.chatConversationDao().listAllForUser("snapshot-user").isNotEmpty(),
                "the write of the other connection did not land",
            )
            assertTrue(
                db.chatMessageDao().listAllForUser("snapshot-user").isNotEmpty(),
                "the message of the other connection did not land",
            )
        }
}
