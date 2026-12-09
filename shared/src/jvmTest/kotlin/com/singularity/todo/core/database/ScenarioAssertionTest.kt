package com.singularity.todo.core.database

import androidx.sqlite.execSQL
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The contract of a scenario's expectation — the query that answers it.
 *
 * The file is not named `Migration*Test` on purpose: the arch gate holds every
 * migration test to the shared fixture, and this file builds no migrated
 * database — it holds the reader of a scenario to its contract.
 *
 * A scenario says what a column must hold after the migration, and the
 * runner reads that column with one query. The query has to answer exactly
 * one thing, so the runner insists on exactly one row:
 *
 * - a query that returns no row has lost the row the scenario planted, and
 *   reading it as a value would let the loss pass as the expectation — a
 *   scenario that expects `null` would accept a row that is simply gone;
 * - a query that returns more than one row has no single first column to
 *   speak of, and the extra rows would be ignored;
 * - a SQL NULL is a value of its own, and it reads as the text `null`, which
 *   is what a scenario writes as `equals: null`.
 *
 * The failure names the step, the scenario and the query, because a report
 * that does not leaves the reader to guess which of the scenarios in the file
 * broke.
 *
 * The value the scenario declares is compared with the value the query
 * answered: two spellings of one real are one value, and a real is not an
 * integer.
 */
@Tag("slow")
class ScenarioAssertionTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()

    /** The name a failure under the scenario is reported with. */
    private val context = scenarioContext(31, 32, "a claim")

    @Test
    fun `a null column is a value of its own`() {
        fixture.connect().use { connection ->
            assertEquals("null", firstText(connection, "SELECT NULL", context))
        }
    }

    @Test
    fun `a query that returns no row fails`() {
        val sql = "SELECT 1 WHERE 0"
        fixture.connect().use { connection ->
            val failure =
                assertFailsWith<AssertionError> {
                    firstText(connection, sql, context)
                }
            assertTrue(failure.message.orEmpty().contains("returned none"), failure.message.orEmpty())
            assertNamesTheScenario(failure, sql)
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
                    firstText(connection, sql, context)
                }
            assertTrue(failure.message.orEmpty().contains("returned more"), failure.message.orEmpty())
            assertNamesTheScenario(failure, sql)
        }
    }

    @Test
    fun `a query that returns one row reads its first column`() {
        fixture.connect().use { connection ->
            connection.execSQL("CREATE TABLE rows_to_read (value TEXT)")
            connection.execSQL("INSERT INTO rows_to_read (value) VALUES ('one')")
            assertEquals("one", firstText(connection, "SELECT value FROM rows_to_read", context))
        }
    }

    @Test
    fun `two spellings of one real are one value`() {
        assertTrue(valuesAgree("1e+20", "1.0e+20"))
        assertTrue(valuesAgree("1.5", "1.5"))
    }

    @Test
    fun `a real is not an integer`() {
        assertFalse(valuesAgree("1", "1.0"))
        assertFalse(valuesAgree("1e+20", "2e+20"))
    }

    @Test
    fun `texts that are not numbers are compared as texts`() {
        assertTrue(valuesAgree("null", "null"))
        assertFalse(valuesAgree("null", "1.0"))
    }

    /** The failure says which step it was about, which claim broke and what it asked. */
    private fun assertNamesTheScenario(
        failure: AssertionError,
        sql: String,
    ) {
        val message = failure.message.orEmpty()
        assertTrue(message.contains("v31 to v32"), message)
        assertTrue(message.contains("a claim"), message)
        assertTrue(message.contains(sql), message)
    }
}
