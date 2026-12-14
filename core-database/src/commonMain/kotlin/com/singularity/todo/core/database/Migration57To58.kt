package com.singularity.todo.core.database

import androidx.room3.migration.AutoMigrationSpec

/**
 * Migration from v57 to v58 — the attachment cleanup journal.
 *
 * Room derives the new table from [com.singularity.todo.core.attachments.AttachmentCleanupEntity].
 * No data backfill is needed: the journal is created empty on upgrade.
 */
class Migration57To58 : AutoMigrationSpec
