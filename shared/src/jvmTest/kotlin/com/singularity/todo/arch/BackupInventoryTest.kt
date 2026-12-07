package com.singularity.todo.arch

import com.singularity.todo.core.backup.BackupEntityKind
import com.singularity.todo.core.database.SCHEMA_VERSION
import com.singularity.todo.core.database.schemaFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The archive's inventory accounts for every table of the schema.
 *
 * The section "Что несёт архив" of `docs/architecture/backup.md` says what
 * the portable archive carries and what it does not. The document is the only
 * place the user can read that answer, and a document that falls behind the
 * schema is worse than no document: it says the archive carries the account's
 * content while the code has quietly stopped carrying something.
 *
 * The gate reads two things — the Room schema export and the document — and
 * fails when they disagree. It also reads the code: a kind the archive carries
 * has to be a table the document backs up, so a new kind cannot be added
 * without a verdict for it.
 */
@Tag("fast")
class BackupInventoryTest {
    @Test
    fun `every table of the schema has a verdict in the inventory`() {
        val schema = schemaTables()
        val inventory = inventoryVerdicts()

        val missing = schema - inventory.keys
        assertTrue(
            missing.isEmpty(),
            "these tables of Room schema ${SCHEMA_VERSION} have no verdict in " +
                "docs/architecture/backup.md: $missing — the archive has to say, for " +
                "every table, whether it carries it and why",
        )
    }

    @Test
    fun `the inventory names no table the schema does not have`() {
        val schema = schemaTables()
        val inventory = inventoryVerdicts()

        val stale = inventory.keys - schema
        assertTrue(
            stale.isEmpty(),
            "docs/architecture/backup.md names tables the schema does not have: $stale — " +
                "a table that is gone is not a thing the archive has to decide about",
        )
    }

    @Test
    fun `every kind the archive carries is a table the inventory backs up`() {
        val inventory = inventoryVerdicts()

        for ((kind, table) in carriedTables) {
            assertEquals(
                "backed-up",
                inventory[table],
                "the archive carries $kind, so the inventory has to back up `$table` up — " +
                    "a kind with no verdict is a kind the user cannot find out about",
            )
        }
    }

    /**
     * Every kind of the archive has a table — the map is the whole contract.
     *
     * The check above walks the map and says what each of its entries means.
     * It cannot say that the map holds every kind: a kind added to the enum
     * and left out of the map would pass it, and the kind would be carried by
     * the archive with no verdict in the document and no place in this gate.
     */
    @Test
    fun `every kind of the archive is in the carried tables`() {
        assertEquals(
            BackupEntityKind.entries.toSet(),
            carriedTables.keys,
            "these kinds of the archive are not in the carried tables: " +
                "${BackupEntityKind.entries.filterNot { it in carriedTables.keys }} — a kind the archive " +
                "carries and the gate does not know about is a kind the user cannot find out about",
        )
    }

    /**
     * Two kinds are not carried by the same table.
     *
     * The kind is the archive's word for a row and the table is the
     * database's. Two kinds that name the same table would say that one table
     * is two kinds of row, and the inventory would have no way of showing it.
     */
    @Test
    fun `no two kinds are carried by the same table`() {
        val twice =
            carriedTables.values
                .groupingBy { it }
                .eachCount()
                .filterValues { it > 1 }
                .keys
        assertTrue(
            twice.isEmpty(),
            "these tables are carried by more than one kind: $twice — a table is one kind of row",
        )
    }

    @Test
    fun `every table of the schema is in exactly one section`() {
        val rows = inventoryRows()
        val schema = schemaTables()

        val counted = rows.groupingBy { it.table }.eachCount()
        val twice = counted.filterValues { it > 1 }.keys
        assertTrue(
            twice.isEmpty(),
            "these tables are in the inventory more than once: $twice — a table has one verdict",
        )
        assertEquals(
            schema.size,
            rows.size,
            "the inventory has ${rows.size} rows for ${schema.size} tables of the schema",
        )
    }

    /** The tables of the exported schema of the current Room version. */
    private fun schemaTables(): Set<String> {
        val file = schemaFile(SCHEMA_VERSION)
        assertTrue(file.isFile, "the exported schema is missing at ${file.path}")
        val database = Json.parseToJsonElement(file.readText()).jsonObject["database"]!!.jsonObject
        return database["entities"]!!
            .jsonArray
            .map { it.jsonObject["tableName"]!!.jsonPrimitive.content }
            .toSet()
    }

    /** The table → verdict map the document states. */
    private fun inventoryVerdicts(): Map<String, String> =
        inventoryRows()
            .associate { it.table to it.verdict }

    /** One row of the document's inventory: a table and the verdict it is given. */
    private data class Row(val table: String, val verdict: String)

    /**
     * The rows of the document's four inventory tables, with the verdict of the
     * section they are in.
     *
     * The document is read as markdown rather than as a copy of itself: the row
     * is a table name in backticks in the first cell, and the verdict is the
     * marker the section carries. The marker is a contract rather than prose,
     * so the gate does not have to understand the language the document is
     * written in.
     */
    private fun inventoryRows(): List<Row> {
        val file = inventoryFile()
        assertTrue(file.isFile, "the backup inventory is missing at ${file.path}")

        var verdict: String? = null
        var inSection = false
        return file
            .readLines()
            .mapNotNull { line ->
                when {
                    line.startsWith("## ") -> {
                        // The inventory is one section of a larger document: the
                        // tables after it are the document's own, and they are
                        // not verdicts.
                        inSection = line.startsWith(SECTION)
                        verdict = null
                        null
                    }

                    !inSection -> {
                        null
                    }

                    else -> {
                        val marked = markerVerdict(line)
                        if (marked != null) {
                            verdict = marked
                            null
                        } else {
                            val table = tableIn(line)
                            table?.let {
                                Row(
                                    it,
                                    requireNotNull(verdict) {
                                        "the table `$it` is in no section of the inventory"
                                    },
                                )
                            }
                        }
                    }
                }
            }
    }

    /** The verdict a section marker declares, or null for a line that declares none. */
    private fun markerVerdict(line: String): String? =
        MARKER
            .find(line)
            ?.groupValues
            ?.get(1)
            ?.takeIf { it.isNotBlank() }

    /** The table a row of the inventory names, or null when the row names none. */
    private fun tableIn(line: String): String? {
        val match = ROW.find(line) ?: return null
        return match.groupValues[1]
    }

    /** The document the inventory lives in. */
    private fun inventoryFile(): File {
        val path =
            System.getProperty("backupDoc")
                ?: error("the backupDoc system property is not set — see shared/build.gradle.kts")
        return File(path)
    }

    private companion object {
        /** A row of an inventory table: a backticked table name in the first cell. */
        val ROW = Regex("^\\|\\s*`([a-z_]+)`\\s*\\|")

        /** The marker that says which verdict a section holds. */
        val MARKER = Regex("^<!--\\s*inventory-verdict:\\s*([a-z-]+)\\s*-->$")

        /** The heading of the section the inventory is in. */
        const val SECTION = "## Что несёт архив"

        /**
         * The table every kind of the archive carries.
         *
         * The kind is the archive's own word for the rows; the table is the
         * database's. The gate is what keeps the two in step: a kind with no
         * table here has no verdict in the document, and the document has no
         * kind it can point at.
         */
        val carriedTables: Map<BackupEntityKind, String> =
            mapOf(
                BackupEntityKind.TASKS to "tasks",
                BackupEntityKind.NOTES to "notes",
                BackupEntityKind.PROJECTS to "projects",
                BackupEntityKind.TAGS to "tags",
                BackupEntityKind.TAG_GROUPS to "tag_groups",
                BackupEntityKind.PROJECT_TAG_GROUPS to "project_tag_groups",
                BackupEntityKind.TASK_TAGS to "task_tags",
                BackupEntityKind.TASK_DEPENDENCIES to "task_dependencies",
                BackupEntityKind.CHECKLIST_ITEMS to "checklist_items",
                BackupEntityKind.TASK_REMINDERS to "task_reminders",
                BackupEntityKind.PROJECT_REMINDERS to "project_reminders",
                BackupEntityKind.TIME_ENTRIES to "time_entries",
                BackupEntityKind.AGENDA_VIEWS to "agenda_views",
                BackupEntityKind.SAVED_SEARCHES to "saved_searches",
                BackupEntityKind.ATTACHMENTS to "attachments",
                BackupEntityKind.ATTACHMENT_ANNOTATIONS to "attachment_annotations",
                BackupEntityKind.CHAT_CONVERSATIONS to "chat_conversations",
                BackupEntityKind.CHAT_MESSAGES to "chat_messages",
                BackupEntityKind.PROFILES to "profiles",
            )
    }
}
