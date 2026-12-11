package com.singularity.todo.core.database

import androidx.room3.migration.AutoMigrationSpec

/**
 * Migration from v56 to v57 — the marker that says a reply has been seen.
 *
 * Adds one column, `chat_messages.seen`. Every row that existed before the
 * upgrade takes the column's default, which is 1 — *seen* — and that is the
 * honest value: the reader of an existing transcript has seen the transcript,
 * so an upgrade must not greet them with a badge of replies nobody is waiting
 * for. A reply that lands after the upgrade starts unseen, and the reader who
 * reads it is the one who marks it.
 *
 * Room derives the `ALTER TABLE` from the entity; there is nothing to move,
 * because a transcript is a list of messages and the marker is a property of
 * each of them.
 */
class Migration56To57 : AutoMigrationSpec
