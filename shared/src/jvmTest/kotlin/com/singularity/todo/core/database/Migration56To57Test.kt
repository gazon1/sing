package com.singularity.todo.core.database

import androidx.sqlite.execSQL
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The upgrade that gives a reply the marker the unread count is built from.
 *
 * The marker is a new column on `chat_messages`, so the upgrade has to answer one
 * question: what happens to the replies a transcript already holds? The answer is
 * *seen* — the reader of an existing transcript has read it, and an upgrade that
 * said otherwise would greet them with a badge of replies nobody is waiting for.
 */
@Tag("slow")
class Migration56To57Test {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()

    /** A database a user of v56 would have had, with one reply in it. */
    private fun seedConversation() {
        fixture.connect().use { connection ->
            applyExportedSchema(56, connection)
            connection.execSQL(
                "INSERT INTO chat_conversations (id, user_id, created_at, updated_at) " +
                    "VALUES ('c1', 'u1', 1, 1)",
            )
            connection.execSQL(
                "INSERT INTO chat_messages (id, conversation_id, user_id, role, content, status, position, " +
                    "created_at, updated_at) " +
                    "VALUES ('m1', 'c1', 'u1', 'Assistant', 'the old answer', 'Completed', 0, 1, 1)",
            )
        }
    }

    @Test
    fun `the reply of an existing transcript survives the upgrade`() =
        runTest {
            seedConversation()
            val db = fixture.database()
            try {
                val rows =
                    db.useConnection(isReadOnly = true) { transactor ->
                        transactor.usePrepared(
                            "SELECT id, content, seen FROM chat_messages ORDER BY position",
                        ) { statement ->
                            buildList {
                                while (statement.step()) {
                                    add(
                                        listOf(
                                            statement.getText(0),
                                            statement.getText(1),
                                            statement.getLong(2).toString(),
                                        ),
                                    )
                                }
                            }
                        }
                    }
                assertEquals(
                    listOf(listOf("m1", "the old answer", "1")),
                    rows,
                    "the reply must survive the upgrade, and it must come back seen",
                )
            } finally {
                db.close()
            }
        }

    @Test
    fun `a reply written after the upgrade starts unseen`() =
        runTest {
            seedConversation()
            val db = fixture.database()
            try {
                db.useConnection(isReadOnly = false) { transactor ->
                    transactor.usePrepared(
                        "INSERT INTO chat_messages (id, conversation_id, user_id, role, content, status, " +
                            "position, created_at, updated_at, seen) " +
                            "VALUES ('m2', 'c1', 'u1', 'Assistant', 'the new answer', 'Completed', 1, 2, 2, 0)",
                    ) { statement ->
                        statement.step()
                    }
                }
                val unseen =
                    db.useConnection(isReadOnly = true) { transactor ->
                        transactor.usePrepared("SELECT COUNT(*) FROM chat_messages WHERE seen = 0") { statement ->
                            statement.step()
                            statement.getLong(0)
                        }
                    }
                assertEquals(
                    1L,
                    unseen,
                    "a reply the reader has not read yet must be counted, and only that one",
                )
            } finally {
                db.close()
            }
        }
}
