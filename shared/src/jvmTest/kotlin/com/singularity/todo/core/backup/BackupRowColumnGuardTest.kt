package com.singularity.todo.core.backup

import com.singularity.todo.core.database.SCHEMA_VERSION
import com.singularity.todo.core.database.schemaFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every column of an entity is declared by the backup row that mirrors it.
 *
 * ## What this is about
 *
 * The backup rows are written by hand: each entity's mapping names its columns
 * one by one, and nothing compared that list with the entity it claims to
 * mirror. A column added to an entity therefore compiles cleanly and never
 * reaches an archive — and the task's parent link was lost exactly this way: the
 * column existed, the backup row had no field for it, and every test stayed
 * green until a restore gave back a flat list of tasks.
 *
 * ## What the check does
 *
 * For every entity that has a backup row, it takes the entity's declared
 * properties and asks the row whether it declares a field for each of them. The
 * column names come from Room's own exported schema, so the failure names the
 * column the database knows it by.
 *
 * The exclusions are a written list with a reason each — see [BackupRowCoverage] —
 * and a property that is not on it is expected in the row.
 *
 * The failure names the entity, the column and the row type, because the person
 * reading it is looking at one of them and needs to know which row to open.
 */
@Tag("fast")
class BackupRowColumnGuardTest {
    /**
     * The check itself: every column of every backed-up entity is declared by
     * the row that mirrors it.
     */
    @Test
    fun everyColumnOfAnEntityIsDeclaredByTheRowThatMirrorsIt() {
        val problems =
            backupRowCoverages.flatMap { coverage ->
                missingColumns(coverage, schemaColumns(coverage.table))
            }

        assertTrue(
            problems.isEmpty(),
            problems.joinToString("\n") {
                "a column of an entity has no field in the backup row that mirrors it: $it"
            },
        )
    }

    /**
     * The exclusions are real: each one names a property the entity has, and
     * says why the row does not carry it.
     *
     * An exclusion that names nothing, or that gives no reason, is a hole in the
     * check — it would let a column through that no one ever looked at.
     */
    @Test
    fun everyExclusionNamesAPropertyTheEntityHasAndSaysWhy() {
        val problems = mutableListOf<String>()
        for (coverage in backupRowCoverages) {
            val properties = coverage.entity.entityProperties()
            for ((property, reason) in coverage.excluded) {
                if (property !in properties) {
                    problems +=
                        "the row '${coverage.rowType}' excludes '$property', and the entity " +
                        "'${coverage.entity.simpleName}' has no such property"
                }
                if (reason.isBlank()) {
                    problems +=
                        "the row '${coverage.rowType}' excludes '$property' without saying why"
                }
            }
        }

        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    /**
     * Every table of the database is either backed up or says why it is not.
     *
     * The column guard reads a table of pairs, and a pair that is missing a
     * table is a table nobody checks. So the tables of the exported schema are
     * compared against the two lists: the ones with a backup row, and the ones
     * that deliberately have none. A table that is in neither is a row type
     * nobody wrote — or a row type somebody forgot to declare.
     */
    @Test
    fun everyTableOfTheDatabaseIsEitherBackedUpOrSaysWhyItIsNot() {
        val declared =
            (backupRowCoverages.map { it.table } + tablesWithoutABackupRow.keys).toSet()
        val actual = schemaTables()

        assertEquals(
            emptySet<String>(),
            actual - declared,
            "these tables of the database are neither backed up nor declared as deliberately " +
                "not backed up — so nothing checks them",
        )
        assertEquals(
            emptySet<String>(),
            declared - actual,
            "these rows are declared as backed up, and the database has no such table",
        )
    }

    /**
     * The control: a column of an entity that the row does not declare is
     * reported, and the report names the entity, the column and the row type.
     *
     * A check that cannot go red is a check that says nothing, so the check is
     * run against a row type that is deliberately the wrong one for the entity.
     */
    @Test
    fun aColumnTheRowDoesNotDeclareIsReported() {
        val task = backupRowCoverages.first { it.rowType == "TaskDto" }
        val wrong =
            BackupRowCoverage(
                entity = task.entity,
                table = task.table,
                row = TaskTagDto::class.java,
                rowType = "TaskTagDto",
                excluded = emptyMap(),
            )

        val problems = missingColumns(wrong, schemaColumns(wrong.table))

        assertTrue(problems.isNotEmpty(), "the columns the row does not declare are reported")
        val problem = problems.first { it.contains("'title'") }
        assertTrue(
            problem.contains("TaskEntity"),
            "the report names the entity: $problem",
        )
        assertTrue(
            problem.contains("'title'"),
            "the report names the column: $problem",
        )
        assertTrue(
            problem.contains("TaskTagDto"),
            "the report names the row type: $problem",
        )
    }
}

// ── the exported schema ──────────────────────────────────────────────────────

/** The database's own exported schema — Room's account of what the tables are. */
private val exportedSchema by lazy {
    val file = schemaFile(SCHEMA_VERSION)
    assertTrue(file.isFile, "the exported schema of v$SCHEMA_VERSION is missing at $file")
    Json.parseToJsonElement(file.readText()).jsonObject["database"]!!.jsonObject
}

/** The tables of the exported schema. */
private fun schemaTables(): Set<String> =
    exportedSchema["entities"]!!
        .jsonArray
        .map { it.jsonObject["tableName"]!!.jsonPrimitive.content }
        .toSet()

/**
 * The columns of a table, by the property that holds them.
 *
 * The schema names a column by the property it belongs to, and the property is
 * the name the backup row declares its field under — so the two can be compared.
 */
private fun schemaColumns(table: String): Map<String, String> {
    val entity =
        exportedSchema["entities"]!!
            .jsonArray
            .map { it.jsonObject }
            .firstOrNull { it["tableName"]!!.jsonPrimitive.content == table }
            ?: error("the exported schema has no table '$table'")
    return entity["fields"]!!
        .jsonArray
        .map { it.jsonObject }
        .associate { field ->
            val path = field["fieldPath"]!!.jsonPrimitive.content
            val column = field["columnName"]!!.jsonPrimitive.content
            path to column
        }
}
