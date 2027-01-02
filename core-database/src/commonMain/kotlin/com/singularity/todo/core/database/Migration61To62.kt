package com.singularity.todo.core.database

import androidx.room3.migration.AutoMigrationSpec

/**
 * Migration from v61 to v62 — the recaps table.
 *
 * Adds one table, `recaps`: one row per period that has been recapped, with the
 * facts the period held and the titles of the tasks that were completed in it.
 * Room derives the table and its indices from the entity; there is nothing to
 * move, because a database that has never heard of a recap has no recap to keep.
 *
 * The recaps are local: they are a reading of one device's own data, and a
 * recap written on another device would be a reading of that device's data.
 */
class Migration61To62 : AutoMigrationSpec
