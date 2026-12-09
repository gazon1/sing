package com.singularity.todo.core.database

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The contract the upgrade test reads its rows under.
 *
 * The populated upgrade test asks its questions one row at a time, through
 * Room's own transactor and through the file itself. Both have to answer
 * strictly, or a lost row reads as a value:
 *
 * - a query that returns no row has lost the row the fixture planted, and
 *   reading it as a value would let the loss pass as the expectation — the
 *   expectation may well be `null`, so the loss would pass as it;
 * - a query that returns more than one row has no single first column to
 *   speak of, and the extra rows would be ignored;
 * - a SQL NULL is a value of its own, and it reads as the text `null`, which
 *   is what SQLite itself prints for it.
 *
 * The failure names the query, because a report that does not leaves the
 * reader to guess which of the queries in the test broke.
 */
@Tag("slow")
class UpgradeScalarQueryTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()

    /** The name a failure under the query is reported with. */
    private val context = "the upgraded database"

    @Test
    fun `a null column is a value of its own`() {
        fixture.connect().use { connection ->
            assertEquals("null", read(connection, "SELECT NULL"))
        }
    }

    @Test
    fun `a query that returns no row fails`() {
        val sql = "SELECT 1 WHERE 0"
        fixture.connect().use { connection ->
            val failure =
                assertFailsWith<AssertionError> {
                    read(connection, sql)
                }
            assertTrue(failure.message.orEmpty().contains("returned none"), failure.message.orEmpty())
            assertNamesTheQuery(failure, sql)
        }
    }

    @Test
    fun `a query that returns more than one row fails`() {
        val sql = "SELECT value FROM rows_to_read"
        fixture.connect().use { connection ->
            connection.execSQL("CREATE TABLE rows_to_read (value TEXT)")
            connection.execSQL("INSERT INTO rows_to_read (value) VALUES ('one'), ('two')")
            val failure =
                assertFailsWith<AssertionError> {
                    read(connection, sql)
                }
            assertTrue(failure.message.orEmpty().contains("returned more"), failure.message.orEmpty())
            assertNamesTheQuery(failure, sql)
        }
    }

    @Test
    fun `a query that returns one row reads its first column`() {
        fixture.connect().use { connection ->
            connection.execSQL("CREATE TABLE rows_to_read (value TEXT)")
            connection.execSQL("INSERT INTO rows_to_read (value) VALUES ('one')")
            assertEquals("one", read(connection, "SELECT value FROM rows_to_read"))
        }
    }

    /** The value the query answers, read under the contract the upgrade test reads under. */
    private fun read(
        connection: SQLiteConnection,
        sql: String,
    ): String {
        val statement = connection.prepare(sql)
        try {
            return singleText(statement, sql, context)
        } finally {
            statement.close()
        }
    }

    /** The failure says which query it was about and what it asked. */
    private fun assertNamesTheQuery(
        failure: AssertionError,
        sql: String,
    ) {
        val message = failure.message.orEmpty()
        assertTrue(message.contains(context), message)
        assertTrue(message.contains(sql), message)
    }
}
