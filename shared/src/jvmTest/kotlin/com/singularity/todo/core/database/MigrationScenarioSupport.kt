package com.singularity.todo.core.database

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * One value the scenario expects to find after the migration.
 *
 * A query and the text its first column must hold. The text is a string
 * because that is what a column comes back as, and a scenario that expects a
 * number says `equals: 0` — which reads as the number it means.
 *
 * The query must return exactly one row: a query that returns none has no
 * value to compare, and a query that returns many has no single first column.
 * Both are defects of the scenario, and both are reported as such.
 */
data class MigrationExpect(val sql: String, val equals: String)

/**
 * One thing a scenario plants before the migration runs.
 *
 * A statement is a statement. A task row is planted by the fixture that knows
 * what the older schema demands — a scenario says which task it needs and
 * which one column of it is the point, and the fixture fills the rest.
 */
sealed interface MigrationSeed {
    /** A statement, run as it is written. */
    data class Sql(val statement: String) : MigrationSeed

    /** A task row, planted by the legacy-task fixture. */
    data class LegacyTask(val id: String, val columns: Map<String, String>) : MigrationSeed
}

/**
 * The fixture behind the generated [GeneratedMigrationScenarioTest].
 *
 * ## The property
 *
 * A migration that produces the right schema and loses the data is still a
 * broken upgrade, and a schema-shaped test cannot see it. The scenarios say
 * what the data must look like afterwards: a backfilled column, a row that was
 * deleted because it could not satisfy a NOT NULL constraint, a link that
 * survived a table rebuild.
 *
 * ## How one scenario runs
 *
 * 1. The exported schema of the scenario's version is applied to an empty
 *    file — Room's own DDL, so the fixture is what a user of that version
 *    would have had.
 * 2. The scenario's rows are planted, and its statements are run. This is the
 *    arrangement: the state a user could really have had.
 * 3. The file is opened through Room, which runs the whole chain and then
 *    validates the schema it produced. Room's own check is part of the
 *    assertion; the scenarios only have to hand it a database worth checking.
 * 4. The scenario's queries are run against the upgraded file, and their
 *    first column is compared with the value the scenario declares.
 *
 * ## Why the chain, and not one step
 *
 * Room applies the whole chain from the fixture's version, so a scenario
 * written for 31 → 32 is checked against the head schema. The step's own
 * effect is still what the scenario asserts — a backfill that happened at 31 →
 * 32 is visible at the head — but a scenario cannot claim that the *only*
 * thing that changed between 31 and 32 was its own. A scenario that needs
 * that has to say so in its own name.
 */
internal suspend fun runMigrationScenario(
    from: Int,
    to: Int,
    name: String,
    seed: List<MigrationSeed>,
    expect: List<MigrationExpect>,
) {
    DatabaseTestFixture.onDisk().use { fixture ->
        fixture.connect().use { connection ->
            applyExportedSchema(from, connection)
            for (item in seed) {
                when (item) {
                    is MigrationSeed.Sql -> {
                        connection.execSQL(item.statement)
                    }

                    is MigrationSeed.LegacyTask -> {
                        insertLegacyTask(
                            connection,
                            id = item.id,
                            columns = item.columns,
                        )
                    }
                }
            }
        }

        // Opening through Room runs the chain, and Room validates the schema it
        // finds against the entities the code declares. A migration that
        // produces something else fails here, before the scenario is even read.
        //
        // Building the database object does NOT open the file: Room opens on the
        // first access. A read of the tasks table is the cheapest probe — the
        // table exists in every version, and the row does not, so the read
        // returns nothing and changes nothing. Without it the chain never runs
        // and the scenario reads the fixture as it was planted.
        val database = fixture.database()
        database.taskDao().getById("__scenario_probe__")

        fixture.connect().use { connection ->
            for (check in expect) {
                val actual = firstText(connection, check.sql, scenarioContext(from, to, name))
                assertTrue(
                    valuesAgree(check.equals, actual),
                    "v$from to v$to — $name: the query must return the value the " +
                        "scenario declares — ${check.sql}: the scenario declares " +
                        "'${check.equals}', the query answered '$actual'",
                )
            }
        }
    }
}

/**
 * The name the failure of one scenario is reported under.
 *
 * A failure in a migration scenario has to say which step it was about and
 * which claim it broke — the version pair is what the step is, and the name
 * is what the claim is.
 */
internal fun scenarioContext(
    from: Int,
    to: Int,
    name: String,
): String = "v$from to v$to — $name"

/**
 * The first column of the one row the query returns, as text.
 *
 * A NULL reads as the text `null`, which is what SQLite itself prints for it.
 * A scenario that wants to assert a NULL says `equals: null`, and a scenario
 * that wants to assert the string "null" has to say so in its query.
 *
 * The query must return exactly one row, and the two ways it can fail to are
 * not the same thing: a query that returns *no* row has lost the row the
 * scenario planted, and a query that returns *more* than one has no single
 * first column to speak of. Reading the first row of a query that returned
 * none would take the loss for a value — and `equals: null` is a value a
 * scenario may well expect, so the loss would pass as the expectation.
 *
 * The message names the step, the scenario and the query, because a failure
 * without them leaves the reader to guess which of the scenarios in the file
 * broke and what it asked the database.
 */
internal fun firstText(
    connection: SQLiteConnection,
    sql: String,
    context: String,
): String {
    val statement = connection.prepare(sql)
    try {
        return singleText(statement, sql, context)
    } finally {
        statement.close()
    }
}

/**
 * The first column of the one row the statement returns, as text.
 *
 * The same contract [firstText] holds, over a statement the caller already
 * has — the upgrade test reads its rows through Room's own transactor and
 * through the file itself, and both have to answer exactly as strictly as the
 * scenario runner does.
 *
 * A query that returns no row has lost the row the test planted, and reading
 * it as a value would let the loss pass as the expectation; a query that
 * returns more than one row has no single first column to speak of, and the
 * extra rows would be ignored. A SQL NULL is a value of its own and reads as
 * the text `null`, which is what SQLite itself prints for it.
 */
internal fun singleText(
    statement: SQLiteStatement,
    sql: String,
    context: String,
): String {
    if (!statement.step()) {
        fail("$context: the query must return exactly one row, and it returned none — $sql")
    }
    val value = if (statement.isNull(0)) "null" else statement.getText(0)
    if (statement.step()) {
        fail("$context: the query must return exactly one row, and it returned more — $sql")
    }
    return value
}

/**
 * Whether the value the scenario declared is the value the query answered.
 *
 * Two texts that are the same are the same value. Two texts that both
 * denote a floating-point number are the same value when the numbers are
 * equal: the file writes the number in its own notation (`1e+20`) and SQLite
 * prints it in its own (`1.0e+20`), and the two notations say one number —
 * a scenario that declared a real and read the same real back must not fail
 * over the spelling.
 *
 * A text that is not a number is compared as text, and a number is compared
 * as a number only when both of them are reals: `1` and `1.0` are not the
 * same value, and a column that turned from an integer into a real is a
 * change a scenario is here to notice.
 */
internal fun valuesAgree(
    expected: String,
    actual: String,
): Boolean {
    if (expected == actual) return true
    val declared = expected.toDoubleOrNull()
    val answered = actual.toDoubleOrNull()
    return declared != null &&
        answered != null &&
        denotesAReal(expected) &&
        denotesAReal(actual) &&
        declared == answered
}

/** Whether the text is a number written the way a real is written. */
private fun denotesAReal(text: String): Boolean = text.any { it == '.' || it == 'e' || it == 'E' }
