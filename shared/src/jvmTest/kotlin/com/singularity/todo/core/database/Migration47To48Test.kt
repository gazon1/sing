package com.singularity.todo.core.database

import androidx.sqlite.SQLiteException
import androidx.sqlite.execSQL
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Tag("slow")
class Migration47To48Test {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()

    private fun openMigrated(): AppDatabase {
        fixture.connect().use { connection ->
            applyExportedSchema(47, connection)
            // Two live tags that are the same label apart from case/trim.
            connection.execSQL(
                """
                INSERT INTO tags (id, user_id, name, color, created_at, updated_at, deleted_at, server_version, sync_status, sort_order)
                VALUES ('t1', 'u1', 'Invoice', 1, 1000, 1000, NULL, 0, 'LOCAL_ONLY', 0)
                """,
            )
            connection.execSQL(
                """
                INSERT INTO tags (id, user_id, name, color, created_at, updated_at, deleted_at, server_version, sync_status, sort_order)
                VALUES ('t2', 'u1', '  invoice  ', 2, 1001, 1001, NULL, 0, 'LOCAL_ONLY', 0)
                """,
            )
            // A soft-deleted tag with the same label — must survive untouched.
            connection.execSQL(
                """
                INSERT INTO tags (id, user_id, name, color, created_at, updated_at, deleted_at, server_version, sync_status, sort_order)
                VALUES ('t3', 'u1', 'Invoice', 3, 1002, 1002, 9999, 0, 'LOCAL_ONLY', 0)
                """,
            )
            // A trashed tag with a label of its own — the one the partial
            // index leaves free, because a trashed tag must not block
            // recreating the label.
            connection.execSQL(
                """
                INSERT INTO tags (id, user_id, name, color, created_at, updated_at, deleted_at, server_version, sync_status, sort_order)
                VALUES ('t4', 'u1', 'Archived', 4, 1003, 1003, 9999, 0, 'LOCAL_ONLY', 0)
                """,
            )
            // task_tags pointing at both live duplicates.
            connection.execSQL("INSERT INTO task_tags (task_id, tag_id) VALUES ('task-a', 't1')")
            connection.execSQL("INSERT INTO task_tags (task_id, tag_id) VALUES ('task-b', 't2')")
        }
        return fixture.database()
    }

    @Test
    fun `the normalized column exists after the upgrade`() =
        runTest {
            val db = openMigrated()
            try {
                val columns =
                    db.useConnection(isReadOnly = true) { transactor ->
                        transactor.usePrepared("PRAGMA table_info(tags)") { statement ->
                            buildList {
                                while (statement.step()) {
                                    add(statement.getText(1))
                                }
                            }
                        }
                    }
                assertTrue("name_normalized" in columns, "the upgrade must add name_normalized: $columns")
            } finally {
                db.close()
            }
        }

    @Test
    fun `live duplicates merge into one tag`() =
        runTest {
            val db = openMigrated()
            try {
                val liveCount =
                    db.useConnection(isReadOnly = true) { transactor ->
                        transactor.usePrepared(
                            "SELECT COUNT(*) FROM tags WHERE user_id = 'u1' AND deleted_at IS NULL",
                        ) { s ->
                            assertTrue(s.step())
                            s.getLong(0)
                        }
                    }
                assertEquals(1L, liveCount, "the two live duplicates must collapse to one")
                // The survivor keeps what the user wrote: the merge drops the
                // duplicate row, it does not rewrite the row that stays.
                val survivor =
                    db.useConnection(isReadOnly = true) { transactor ->
                        transactor.usePrepared(
                            "SELECT id, user_id, name, name_normalized, color, created_at, updated_at " +
                                "FROM tags WHERE user_id = 'u1' AND deleted_at IS NULL",
                        ) { s ->
                            assertTrue(s.step(), "the survivor must be there")
                            val row =
                                listOf(
                                    s.getText(0),
                                    s.getText(1),
                                    s.getText(2),
                                    s.getText(3),
                                    s.getLong(4),
                                    s.getLong(5),
                                    s.getLong(6),
                                )
                            assertTrue(!s.step(), "exactly one row may survive")
                            row
                        }
                    }
                assertEquals(
                    listOf("t1", "u1", "Invoice", "invoice", 1L, 1000L, 1000L),
                    survivor,
                    "the surviving tag must keep the values the user wrote",
                )
                // the soft-deleted one survives
                val deletedCount =
                    db.useConnection(isReadOnly = true) { transactor ->
                        transactor.usePrepared(
                            "SELECT COUNT(*) FROM tags WHERE user_id = 'u1' AND deleted_at IS NOT NULL",
                        ) { s ->
                            assertTrue(s.step())
                            s.getLong(0)
                        }
                    }
                assertEquals(2L, deletedCount, "both trashed tags must survive the merge")
            } finally {
                db.close()
            }
        }

    @Test
    fun `task_tags are re-pointed at the survivor`() =
        runTest {
            val db = openMigrated()
            try {
                val survivors =
                    db.useConnection(isReadOnly = true) { transactor ->
                        transactor.usePrepared("SELECT tag_id FROM task_tags ORDER BY task_id") { s ->
                            buildList {
                                while (s.step()) {
                                    add(s.getText(0))
                                }
                            }
                        }
                    }
                assertTrue(survivors.all { it == "t1" }, "all task_tags must point at the survivor t1: $survivors")
                assertEquals(2, survivors.size, "both associations must survive")
            } finally {
                db.close()
            }
        }

    @Test
    fun `the partial unique index exists`() =
        runTest {
            val db = openMigrated()
            try {
                val indexes =
                    db.useConnection(isReadOnly = true) { transactor ->
                        transactor.usePrepared(
                            "SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'tags'",
                        ) { s ->
                            buildList {
                                while (s.step()) {
                                    add(s.getText(0))
                                }
                            }
                        }
                    }
                assertTrue("index_tags_user_id_name_normalized" in indexes, "partial unique index must exist: $indexes")

                // A name is not a guarantee: the index has to be the one the step
                // promises — unique, and partial, so that a trashed tag may
                // take the name of a live one again.
                val unique =
                    db.useConnection(isReadOnly = true) { transactor ->
                        transactor.usePrepared(
                            "SELECT COUNT(*) FROM pragma_index_list('tags') " +
                                "WHERE name = 'index_tags_user_id_name_normalized' AND \"unique\" = 1",
                        ) { s ->
                            assertTrue(s.step())
                            s.getLong(0)
                        }
                    }
                assertEquals(1L, unique, "the index on the normalized tag name must be UNIQUE")

                // The columns are the contract too: an index over the raw name
                // would let "Invoice" and "invoice" be two tags, and a name is
                // exactly what a person cannot tell apart.
                val columns =
                    db.useConnection(isReadOnly = true) { transactor ->
                        transactor.usePrepared(
                            "SELECT name FROM pragma_index_info('index_tags_user_id_name_normalized') ORDER BY seqno",
                        ) { s ->
                            buildList {
                                while (s.step()) {
                                    add(s.getText(0))
                                }
                            }
                        }
                    }
                assertEquals(
                    listOf("user_id", "name_normalized"),
                    columns,
                    "the index has to cover the normalized name, not the name a person typed",
                )

                val definition =
                    db.useConnection(isReadOnly = true) { transactor ->
                        transactor.usePrepared(
                            "SELECT sql FROM sqlite_master WHERE type = 'index' " +
                                "AND name = 'index_tags_user_id_name_normalized'",
                        ) { s ->
                            assertTrue(s.step())
                            s.getText(0)
                        }
                    }
                val written = definition.replace("`", "").uppercase()
                assertTrue(
                    written.contains("WHERE") && written.contains("DELETED_AT IS NULL"),
                    "the index must be partial — a trashed tag may take the name again: $definition",
                )
            } finally {
                db.close()
            }
        }

    /**
     * A live tag whose name normalizes to a live one's name is refused.
     *
     * The index is over the normalized name, so a label written differently —
     * another case, a space around it — is the same label, and the database
     * says so. A name that a person cannot tell apart is one tag, and the row
     * that says otherwise is refused rather than carried.
     *
     * The row written here differs from the live one in the raw name only:
     * `name` is another case of it, `name_normalized` is the same value. An
     * index over the raw name would accept this row, and the two tags would be
     * the same label twice.
     */
    @Test
    fun `a live tag with the same normalized name is refused`() =
        runTest {
            val db = openMigrated()
            try {
                val failure =
                    assertFailsWith<SQLiteException> {
                        db.useConnection(isReadOnly = false) { transactor ->
                            transactor.usePrepared(
                                "INSERT INTO tags (id, user_id, name, name_normalized, color, created_at, " +
                                    "updated_at, sort_order, server_version, sync_status) " +
                                    "VALUES ('t9', 'u1', 'INVOICE', 'invoice', 1, 2000, 2000, 0, 0, 'LOCAL_ONLY')",
                            ) { s ->
                                s.step()
                            }
                        }
                    }
                assertTrue(
                    failure.message.orEmpty().contains("UNIQUE constraint failed"),
                    "the refusal must be the unique index's own: ${failure.message}",
                )
            } finally {
                db.close()
            }
        }

    /**
     * A trashed tag does not block recreating its label.
     *
     * The index is partial — it holds the live tags only — so a label that was
     * trashed can be used again. The row written here carries the normalized
     * name of a trashed tag, and it is accepted: the trashed row is not in the
     * index, and a label a person has thrown away is a label they may write
     * again.
     *
     * An index over every row would refuse it, and the predicate would be a
     * statement about the text of a definition rather than about what the
     * database does.
     */
    @Test
    fun `a live tag may take the name of a trashed tag`() =
        runTest {
            val db = openMigrated()
            try {
                db.useConnection(isReadOnly = false) { transactor ->
                    transactor.usePrepared(
                        "INSERT INTO tags (id, user_id, name, name_normalized, color, created_at, " +
                            "updated_at, sort_order, server_version, sync_status) " +
                            "VALUES ('t9', 'u1', 'ARCHIVED', 'archived', 1, 2000, 2000, 0, 0, 'LOCAL_ONLY')",
                    ) { s ->
                        s.step()
                    }
                }
                val live =
                    db.useConnection(isReadOnly = true) { transactor ->
                        transactor.usePrepared(
                            "SELECT COUNT(*) FROM tags WHERE user_id = 'u1' AND deleted_at IS NULL " +
                                "AND name_normalized = 'archived'",
                        ) { s ->
                            assertTrue(s.step())
                            s.getLong(0)
                        }
                    }
                assertEquals(1L, live, "the label of a trashed tag must be free to use again")
            } finally {
                db.close()
            }
        }

    /**
     * A task that is linked to a tag *and* to its duplicate cannot be carried
     * by this step.
     *
     * The step re-points every link that named a duplicate at the survivor of
     * its group. A task linked to both the survivor and the duplicate would be
     * left with the same link twice, and `task_tags` says a task is linked to
     * a tag once — so the re-pointing trips the primary key and the upgrade
     * is refused.
     *
     * The step is not changed here: this change declares the range and proves
     * it, and a step that carries a database is a different piece of work. What
     * this test holds is the property the app depends on either way — the
     * upgrade refuses the database, and the rows are still in the file when it
     * does: nothing is wiped, and the file is there to be repaired.
     */
    @Test
    fun `a task linked to a tag and to its duplicate is refused, and its rows are still there`() =
        runTest {
            fixture.connect().use { connection ->
                applyExportedSchema(47, connection)
                connection.execSQL(
                    """
                    INSERT INTO tags (id, user_id, name, color, created_at, updated_at, deleted_at, server_version, sync_status, sort_order)
                    VALUES ('g1', 'u1', 'Errands', 1, 1000, 1000, NULL, 0, 'LOCAL_ONLY', 0)
                    """,
                )
                connection.execSQL(
                    """
                    INSERT INTO tags (id, user_id, name, color, created_at, updated_at, deleted_at, server_version, sync_status, sort_order)
                    VALUES ('g2', 'u1', '  errands  ', 2, 1001, 1001, NULL, 0, 'LOCAL_ONLY', 0)
                    """,
                )
                // The same task, linked to the tag that survives and to the one
                // that is merged away.
                connection.execSQL("INSERT INTO task_tags (task_id, tag_id) VALUES ('task-a', 'g1')")
                connection.execSQL("INSERT INTO task_tags (task_id, tag_id) VALUES ('task-a', 'g2')")
            }

            val failure =
                assertFailsWith<SQLiteException> {
                    fixture.database().useConnection(isReadOnly = true) { transactor ->
                        transactor.usePrepared("SELECT COUNT(*) FROM tags") { statement ->
                            statement.step()
                        }
                    }
                }
            assertTrue(
                failure.message.orEmpty().contains("UNIQUE constraint failed: task_tags"),
                "the refusal must name the constraint the step trips: ${failure.message}",
            )

            // The rows are still in the file: the upgrade was refused, not
            // carried out, and nothing was wiped on the way.
            fixture.connect().use { connection ->
                connection.prepare("SELECT COUNT(*) FROM tags").use { statement ->
                    assertTrue(statement.step(), "the query must answer")
                    assertEquals(2L, statement.getLong(0), "both tags must still be in the file")
                }
                connection.prepare("SELECT COUNT(*) FROM task_tags").use { statement ->
                    assertTrue(statement.step(), "the query must answer")
                    assertEquals(2L, statement.getLong(0), "both links must still be in the file")
                }
            }
        }
}
