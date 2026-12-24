package com.singularity.todo.core.database

import androidx.room3.migration.AutoMigrationSpec

/**
 * Migration from v59 to v60 — the dead-letter shelf learns whose profile it holds.
 *
 * The outbox row names the profile it was queued under and the shadow's key is
 * `(owner, profile)`, so a shelved patch was the one row of the three sync tables that
 * could not say where it came from. Putting it back on the outbox therefore had to
 * *choose* a profile rather than know one, and a wrong choice sends one profile's
 * work under another. #2138.
 *
 * Room derives the column from the entity: `profile_id TEXT NOT NULL DEFAULT ''`.
 *
 * ## Why the default is empty rather than a guess
 *
 * The rows that exist today were shelved before this column did, and nothing in them
 * says which profile they were queued under. A backfill would have to guess, and a
 * guess here files one profile's work under another — silently, to work the user
 * cannot see. So the legacy rows are carried forward *unassigned*: the empty string
 * says "this row's profile is not known", and a put-back of such a row has to ask
 * rather than assume.
 *
 * Unlike the owner column of `Migration37To38`, this migration does **not** clear the
 * table: the rows are the user's own shelved patches, and clearing them would destroy
 * work the user could otherwise put back. The cost of carrying them forward is that a
 * legacy row's profile is unknown, which is a smaller loss than losing the row.
 */
class Migration59To60 : AutoMigrationSpec
