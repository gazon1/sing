package com.singularity.todo.integration

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The migrations of a directory, and the files that are not migrations.
 *
 * The suite applies the migrations of the repository to a real PostgreSQL,
 * and the question "did it apply the migrations of the repository?" has to be
 * answerable. It is not answerable if the suite decides which files are
 * migrations: a file the suite does not recognise is a file the suite does
 * not apply, and a suite that drops it compares the result with the files
 * it kept — a comparison that agrees with itself and says nothing about the
 * file it dropped.
 *
 * So every SQL file of the directory has to be a migration, and a file that
 * is not one is refused BY NAME.
 */
class MigrationsTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `a file named like a migration is a migration`() {
        val file = tempDir.resolve("2026-10-07-sync_schema.sql")
        file.writeText("select 1;" + System.lineSeparator())

        assertEquals(
            listOf(file.toAbsolutePath()),
            Migrations.migrationFilesOf(tempDir),
            "the file was not taken for a migration",
        )
    }

    @Test
    fun `a file that is not named like a migration is refused by name`() {
        tempDir.resolve("notes.sql").writeText("select 1;" + System.lineSeparator())

        val failure =
            assertFailsWith<IllegalStateException> {
                Migrations.migrationFilesOf(tempDir)
            }

        assertTrue(
            failure.message.orEmpty().contains("notes.sql"),
            "the refusal does not name the file it is about: ${failure.message}",
        )
    }

    @Test
    fun `a stray SQL file is refused even when the migrations are there`() {
        tempDir.resolve("2026-10-07-sync_schema.sql").writeText("select 1;" + System.lineSeparator())
        // A month with one digit: a typo that looks like a migration and is
        // not one. The migrations beside it do not make it acceptable.
        tempDir.resolve("2026-10-8-typo.sql").writeText("select 1;" + System.lineSeparator())

        val failure =
            assertFailsWith<IllegalStateException> {
                Migrations.migrationFilesOf(tempDir)
            }

        assertTrue(
            failure.message.orEmpty().contains("2026-10-8-typo.sql"),
            "the refusal does not name the file it is about: ${failure.message}",
        )
    }

    @Test
    fun `a date that is not a date is refused by name`() {
        tempDir.resolve("2026-13-07-thing.sql").writeText("select 1;" + System.lineSeparator())

        val failure =
            assertFailsWith<IllegalStateException> {
                Migrations.migrationFilesOf(tempDir)
            }

        assertTrue(
            failure.message.orEmpty().contains("2026-13-07-thing.sql"),
            "the refusal does not name the file it is about: ${failure.message}",
        )
    }

    @Test
    fun `an empty directory is refused`() {
        val failure =
            assertFailsWith<IllegalStateException> {
                Migrations.migrationFilesOf(tempDir)
            }

        assertTrue(
            failure.message.orEmpty().contains("no SQL file"),
            "the refusal does not say that there is nothing to apply: ${failure.message}",
        )
    }

    @Test
    fun `two files of one day get versions of their own`() {
        val first = tempDir.resolve("2026-10-24-backup_storage_bucket.sql")
        val second = tempDir.resolve("2026-10-24-google_calendar_grants.sql")
        first.writeText("select 1;" + System.lineSeparator())
        second.writeText("select 2;" + System.lineSeparator())

        val files = Migrations.migrationFilesOf(tempDir)

        assertEquals(
            listOf("20261024000000", "20261024000001"),
            Migrations.versionsOf(files),
            "two migrations of one day were given one version",
        )
    }

    @Test
    fun `two migrations cannot share a version`() {
        val failure =
            assertFailsWith<IllegalStateException> {
                Migrations.checkNoVersionCollisions(
                    listOf("20261007000000", "20261007000000", "20261008000000"),
                )
            }

        assertTrue(
            failure.message.orEmpty().contains("20261007000000"),
            "the refusal does not name the version that is shared: ${failure.message}",
        )
    }

    @Test
    fun `the order of the migrations is the order of their dates`() {
        val late = tempDir.resolve("2026-11-22-sync-task-sort-order.sql")
        val early = tempDir.resolve("2026-10-07-sync_schema.sql")
        val middle = tempDir.resolve("2026-10-24-backup_storage_bucket.sql")
        late.writeText("select 1;" + System.lineSeparator())
        early.writeText("select 2;" + System.lineSeparator())
        middle.writeText("select 3;" + System.lineSeparator())

        assertEquals(
            listOf(early, middle, late).map { it.toAbsolutePath() },
            Migrations.migrationFilesOf(tempDir),
            "the migrations are not in the order they are applied in",
        )
    }

    @Test
    fun `every SQL file of the repository is a migration of the suite`() {
        val onDisk =
            Files.newDirectoryStream(Migrations.directory).use { stream ->
                stream
                    .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".sql") }
                    .map { it.fileName.toString() }
                    .sorted()
                    .toList()
            }

        assertEquals(
            onDisk,
            Migrations.files.map { it.fileName.toString() }.sorted(),
            "the suite does not apply every SQL file of the repository",
        )
    }

    @Test
    fun `the file as it was differs from the file as it is in the two grants only`() {
        val current = Migrations.fileNamed(Migrations.SYNC_SCHEMA).readText()
        val previous = Migrations.previousSyncSchemaContent()

        val currentLines = current.lines()
        val previousLines = previous.lines()
        assertEquals(
            currentLines.size,
            previousLines.size,
            "the file as it was has a different number of lines — it is not the file as it is " +
                "with two statements changed",
        )
        val changed =
            currentLines.zip(previousLines).filter { (now, before) -> now != before }
        assertEquals(
            2,
            changed.size,
            "the file as it was differs from the file as it is in ${changed.size} statement(s) " +
                "and not in the two grants the repair changed",
        )
        changed.forEach { (now, before) ->
            assertTrue(
                now.startsWith("grant execute on function public.sync_events_since("),
                "the statement that differs is not a grant of the feed:\n$now",
            )
            assertTrue(
                before.endsWith("(bigint, integer) to ${now.substringAfterLast(" to ")}"),
                "the statement as it was does not name the two-argument signature:\n$before",
            )
        }
    }

    @Test
    fun `the file as it was keeps the revoke of the feed`() {
        val previous = Migrations.previousSyncSchemaContent()

        assertTrue(
            previous.contains(
                "revoke all on function public.sync_events_since(bigint, integer, text) " +
                    "from public, anon, authenticated;",
            ),
            "the file as it was lost the revoke of the feed — the repair was about the grants, " +
                "and a file without the revoke is a file nobody ever had",
        )
    }
}
