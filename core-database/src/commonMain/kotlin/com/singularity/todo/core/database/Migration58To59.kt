package com.singularity.todo.core.database

import androidx.room3.migration.AutoMigrationSpec

/**
 * Migration from v58 to v59 — the profile cleanup journal.
 *
 * Room derives the new table from
 * [com.singularity.todo.core.wipe.ProfileCleanupObligationEntity]. No data backfill is
 * needed: the journal is created empty on upgrade, and the obligations of the
 * profiles that were deleted before this version were lost with the process that
 * owed them.
 */
class Migration58To59 : AutoMigrationSpec
