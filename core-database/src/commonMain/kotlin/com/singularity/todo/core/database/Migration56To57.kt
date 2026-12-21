package com.singularity.todo.core.database

import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Migration from v56 to v57 — a Google event's identity is `(user, calendar, event)`.
 *
 * Both calendar tables keyed a row by `(user_id, event_id)`. That is wrong for a Google
 * event: the id is unique *inside* one calendar and says nothing about the calendar next
 * to it, so the same id can name one event in the user's work calendar and a different one
 * in their personal calendar. With the old key the second row replaced the first — one
 * calendar's event was lost, together with the shadow that said which task it belonged to.
 * Filtering the queries by `calendar_id` could not fix that: the row was gone before any
 * query ran.
 *
 * So the tables are rebuilt with the calendar in the key, and every row is carried over.
 * Nothing is recomputed and nothing is dropped: a shadow keeps its ancestor, its etag, its
 * task link and its tombstone, and an import row keeps its offer and its task link. The
 * rows that could not exist before — the same event id in two calendars — now simply fit.
 *
 * A rebuild is what a primary key change requires: SQLite cannot add a column to a primary
 * key, and `AutoMigrationSpec` cannot describe the table rewrite a differ would need to
 * infer here.
 */
class Migration56To57 : Migration(56, 57) {
    override suspend fun migrate(connection: SQLiteConnection) {
        rebuildTable(
            connection = connection,
            table = "google_event_shadow",
            columns = SHADOW_COLUMNS,
        )
        rebuildTable(
            connection = connection,
            table = "calendar_import_event",
            columns = IMPORT_COLUMNS,
        )
    }

    /**
     * Copies a table into a new one with a new primary key, and swaps it in.
     *
     * The column list is the same for both tables, so the two statements differ only in their
     * names: a helper that took the SQL as an argument would move the schema into the call
     * site, and the call site is where a typo becomes a migration that corrupts a table.
     */
    private fun rebuildTable(
        connection: SQLiteConnection,
        table: String,
        columns: List<Column>,
    ) {
        val definitions = columns.joinToString(", ") { "${it.name} ${it.definition}" }
        val names = columns.joinToString(", ") { "`${it.name}`" }
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS `${table}_new` ($definitions, " +
                "PRIMARY KEY(`user_id`, `calendar_id`, `event_id`))",
        )
        connection.execSQL(
            "INSERT INTO `${table}_new` ($names) SELECT $names FROM `$table`",
        )
        connection.execSQL("DROP TABLE `$table`")
        connection.execSQL("ALTER TABLE `${table}_new` RENAME TO `$table`")
    }

    /**
     * One column of a rebuilt table.
     *
     * The name and the definition are kept apart because the two statements need them
     * apart: the `CREATE` needs the type, the `INSERT` and its `SELECT` need the name
     * alone. A list that mixed the two produced a `SELECT` of `user_id TEXT NOT NULL`,
     * which no column of the table can answer.
     */
    private data class Column(val name: String, val definition: String)

    private companion object {
        /** The shadow's columns, in the order the table declares them. */
        val SHADOW_COLUMNS =
            listOf(
                Column("user_id", "TEXT NOT NULL"),
                Column("event_id", "TEXT NOT NULL"),
                Column("task_id", "TEXT"),
                Column("calendar_id", "TEXT NOT NULL"),
                Column("etag", "TEXT"),
                Column("base_json", "TEXT NOT NULL"),
                Column("remote_updated_at", "INTEGER"),
                Column("cancelled_at", "INTEGER"),
                Column("last_synced_at", "INTEGER NOT NULL"),
            )

        /** The import row's columns, in the order the table declares them. */
        val IMPORT_COLUMNS =
            listOf(
                Column("user_id", "TEXT NOT NULL"),
                Column("event_id", "TEXT NOT NULL"),
                Column("calendar_id", "TEXT NOT NULL"),
                Column("title", "TEXT"),
                Column("description", "TEXT"),
                Column("location", "TEXT"),
                Column("starts_at", "INTEGER"),
                Column("ends_at", "INTEGER"),
                Column("all_day", "INTEGER NOT NULL"),
                Column("recurrence_rule", "TEXT"),
                Column("etag", "TEXT"),
                Column("last_synced_at", "INTEGER NOT NULL"),
                Column("imported_at", "INTEGER NOT NULL"),
                Column("task_id", "TEXT"),
                Column("conflicted_field", "TEXT"),
            )
    }
}
