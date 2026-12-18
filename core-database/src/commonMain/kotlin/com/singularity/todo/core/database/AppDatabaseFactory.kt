package com.singularity.todo.core.database

import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteDriver
import com.singularity.todo.core.database.contract.PlatformPragmas
import com.singularity.todo.core.database.contract.wrappingDriver

/**
 * The seam where [androidx.room3.Room] is referenced.
 *
 * - Encapsulates Room so feature code never imports `androidx.room3.*`.
 * - Its JVM half, `buildInMemoryAppDatabase` in `jvmMain` next to this file, is the one
 *   other file that names Room: `Room.inMemoryDatabaseBuilder` is declared in Room's JVM
 *   source set and cannot be reached from here. See "File-backed only in commonMain".
 * - [wrappingDriver] (the result of [createSqlDriver]) applies per-connection PRAGMAs
 *   (synchronous, cache_size, temp_store, foreign_keys, busy_timeout) on every connection
 *   that Room opens from the pool.
 * - Applies file-level PRAGMAs (journal_mode=WAL) once via
 *   [PlatformPragmas.applyOnceToFile] before the builder is called — WAL is persistent
 *   in the file header and survives across connections.
 * - Keeps the Android-side EROFS workaround centralised — callers pass an absolute
 *   path that the platform already resolved (e.g. via `Context.getDatabasePath`).
 *
 * ## Why wrappingDriver + applyOnceToFile?
 *
 * `journal_mode=WAL` is file-level (written to the header) — applying it once on a new
 * file is sufficient. All other PRAGMAs are per-connection, so they must be set on every
 * connection Room opens. [wrappingDriver] ensures this by intercepting `open()`.
 */
object AppDatabaseFactory {
    /**
     * The hand-written migrations, in one place.
     *
     * A hand-written migration is the one an `AutoMigrationSpec` cannot express: it moves
     * data, or it rebuilds a table in a way a schema differ cannot describe. The list is
     * here — and not written down anywhere else — because a second copy is a second answer
     * to "which migrations exist", and the two drift: a database opened through the
     * shorter copy is silently behind the current schema, and the failure surfaces later
     * as a missing column.
     *
     * The instances are exposed, not only registered, so that a test can hold Room to the
     * versions they claim: `Migration` states the step it covers (`startVersion` /
     * `endVersion`), and `ManualMigrationRegistrationTest` reads those numbers off the very
     * instances Room is given. A gate that read the versions out of the Kotlin sources
     * instead would be a second parser of a language it does not own.
     *
     * The order is the order the steps were written in, not the order they run in: Room
     * walks the chain by version, not by position. [Migration42To43] sits last because it
     * was added after the others.
     */
    val manualMigrations: List<Migration> =
        listOf(
            Migration31To32(),
            // Clears the queue tables, so it cannot be an AutoMigrationSpec — that
            // can only describe a schema change. See Migration37To38.
            Migration37To38(),
            Migration38To39(),
            // Rewrites the stored links so the one grammar reads them, and
            // backfills the note-to-task relation that was never filled.
            Migration44To45(),
            // Adds tasks.series_id without rewriting the `tasks` table: the
            // derived auto-migration drops the table, and the notes that point
            // at a task lose that point. See Migration45To46.
            Migration45To46(),
            // Adds tasks.workflow_state for the same reason: a column on
            // `tasks` cannot be added by the derived auto-migration without
            // rewriting the table. See Migration46To47.
            Migration46To47(),
            // Tag name uniqueness: normalized column, duplicate merge,
            // re-pointed task_tags, partial unique index. See Migration47To48.
            Migration47To48(),
            // Adds profile_id to sync_outbox so a queued patch keeps the profile
            // it was edited under. See Migration48To49.
            Migration48To49(),
            // Adds claimed_at to sync_outbox (later superseded by claim_token). See Migration49To50.
            Migration49To50(),
            // Adds claim_token to sync_outbox. See Migration51To52.
            Migration51To52(),
            // Drops claimed_at from sync_outbox. See Migration52To53.
            Migration52To53(),
            // Adds tasks.sort_order without rewriting the `tasks` table: subtasks
            // keep a stable order. See Migration54To55.
            Migration54To55(),
            // A Google event's identity is (user, calendar, event): the id is unique
            // inside one calendar, so the old key could not hold two of them. See
            // Migration56To57.
            Migration56To57(),
            Migration60To61(),
            // Creates the full-text indexes — virtual tables, which an
            // AutoMigrationSpec cannot describe. See Migration42To43.
            Migration42To43(),
        )

    /**
     * Build the production [AppDatabase] bound to an absolute file path.
     *
     * @param driver the result of [createSqlDriver] — a [SQLiteDriver] that applies
     *   per-connection PRAGMAs on every [SQLiteDriver.open] call.
     * @param dbPath absolute file path. On Android must be inside the app's databases
     *   dir — Room 3 KMP treats a relative `name` as `/` which triggers EROFS.
     *
     * ## Migration discipline
     *
     * Every schema change (new table, new column, dropped column) must register a
     * corresponding [androidx.room3.AutoMigration] in [AppDatabase] and an
     * [androidx.room3.migration.AutoMigrationSpec] in [Migrations].
     *
     * The manual [androidx.room3.migration.Migration]s — the ones an `AutoMigrationSpec`
     * cannot express — are registered in [applyAppMigrations], the one answer to "which
     * migrations exist": this file-backed entry point and the JVM in-memory entry point
     * beside the seam both call it, so neither can fall behind the other.
     *
     * [Migration31To32] (dropped `ai_proposal.task_id` + backfill) needs data movement
     * BEFORE the schema rebuild, which `AutoMigrationSpec.onPostMigrate` cannot express.
     *
     * [Migration42To43] creates the full-text indexes, and an index is a virtual table
     * that no schema differ describes.
     *
     * [Migration45To46] is the third: the derived auto-migration rewrites the whole
     * `tasks` table, and dropping the table fires the foreign key that points the notes
     * at a task. A column can be added without that rewrite.
     *
     * During **active schema development** (adding a new migration), you may
     * temporarily add `.fallbackToDestructiveMigration(dropAllTables = true)` to the
     * builder to skip writing the migration by hand. **Remove it before committing** —
     * leaving it in production builds causes data loss on upgrade.
     *
     * ## File-backed only in commonMain
     *
     * [dbPath] must be a real file path. Room rejects the literal name `":memory:"` in
     * `databaseBuilder`; an in-memory database is only reachable through
     * `Room.inMemoryDatabaseBuilder<T>()`, which is declared in Room's **jvmMain** source
     * set and therefore cannot be called from this commonMain seam.
     *
     * That gap is closed, in the smallest way, by the JVM entry point
     * `buildInMemoryAppDatabase` in the same package (`jvmMain`): it supplies Room's
     * in-memory builder and applies the very same [applyAppMigrations] this method uses.
     * JVM tests reach both modes through the `DatabaseTestFixture` helper in
     * `shared/src/jvmTest`, which owns opening, closing and removing the temp directory.
     * Tests that do want a file may also create a temp directory and pass a file path
     * inside it, as this method expects.
     */
    fun build(
        driver: SQLiteDriver,
        dbPath: String,
    ): AppDatabase {
        // File-level PRAGMAs (journal_mode=WAL) — once, before Room opens the file.
        // WAL is persistent in the header; applying it on every connection is unnecessary.
        PlatformPragmas.applyOnceToFile(driver, dbPath)

        return Room
            .databaseBuilder<AppDatabase>(name = dbPath)
            .setDriver(driver)
            .applyAppMigrations()
            .build()
    }
}

/**
 * Registers the manual migrations for [AppDatabase] on a Room builder.
 *
 * The list itself lives in [AppDatabaseFactory.manualMigrations], because a second copy is
 * a second answer to "which migrations exist" and the two drift: a database opened
 * through the shorter copy is silently behind the current schema, and the failure surfaces
 * later as a missing column. Both entry points — [AppDatabaseFactory.build] here and
 * `buildInMemoryAppDatabase` on the JVM — register them through this function, and the
 * test that holds the migrations to their versions reads the same list.
 */
internal fun RoomDatabase.Builder<AppDatabase>.applyAppMigrations(): RoomDatabase.Builder<AppDatabase> =
    addMigrations(*AppDatabaseFactory.manualMigrations.toTypedArray())
