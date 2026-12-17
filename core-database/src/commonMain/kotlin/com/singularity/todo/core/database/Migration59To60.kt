package com.singularity.todo.core.database

import androidx.room3.migration.AutoMigrationSpec

/**
 * Migration from v59 to v60 — adds the account-level profile lifecycle journal,
 * cursor and tombstone tables.
 *
 * All three tables are new, so Room derives them from their entities. They start
 * empty; the first lifecycle cycle creates a cursor row lazily.
 */
class Migration59To60 : AutoMigrationSpec
