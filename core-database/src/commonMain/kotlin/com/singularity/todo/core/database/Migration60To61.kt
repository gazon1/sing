package com.singularity.todo.core.database

import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/** Existing profiles get a local lifetime; backup and wire schemas stay the same. */
class Migration60To61 : Migration(60, 61) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS sync_owner_incarnations " +
                "(owner_id TEXT NOT NULL PRIMARY KEY, token TEXT NOT NULL, legacy_cursor_allowed INTEGER NOT NULL)",
        )
        connection.execSQL(
            "CREATE TABLE IF NOT EXISTS profile_incarnations " +
                "(profile_id TEXT NOT NULL PRIMARY KEY, token TEXT NOT NULL, legacy_cursor_allowed INTEGER NOT NULL, " +
                "FOREIGN KEY(profile_id) REFERENCES profiles(id) ON DELETE CASCADE)",
        )
        connection.execSQL(
            "INSERT INTO profile_incarnations SELECT id, lower(hex(randomblob(16))), 1 FROM profiles",
        )
    }
}
