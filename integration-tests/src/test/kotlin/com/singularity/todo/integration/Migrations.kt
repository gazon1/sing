package com.singularity.todo.integration

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The repository's migration files, and the work directory the Supabase CLI
 * reads them from.
 *
 * ## Why the work directory exists
 *
 * The Supabase CLI applies the files of `<workdir>/supabase/migrations`, and
 * it only applies the ones whose name it recognises: `<timestamp>_<name>.sql`,
 * where the timestamp is fourteen digits. A file the CLI does not recognise is
 * SKIPPED, with a line in the log saying so.
 *
 * This repository names its migrations `<date>-<name>.sql` — `2026-10-07-sync_schema.sql`
 * — because the date is what a reader, an ADR and a deployment log all use,
 * and because renaming them would rewrite the history those documents quote.
 * The files live in the repository's `infra/supabase/migrations/` directory,
 * and the build hands that directory to the suite.
 *
 * So the CLI is given the files under the names it accepts: the work directory
 * holds a SYMLINK per migration file, named the way the CLI names migrations,
 * pointing at the repository's own file. The bytes the CLI applies are the
 * bytes in the repository — the link is the only thing this module adds, and
 * it adds no SQL of its own.
 *
 * ## Why the mapping is a mapping and not a rename of the repository
 *
 * The version the CLI records is the number in the file name, so the number
 * has to be stable: the same migration must carry the same version in every
 * run, or the history table would claim a migration was applied under one
 * version and applied again under another. The rule is therefore fixed:
 *
 *   * the date becomes the digits — `2026-10-07` becomes `20261007`;
 *   * files are ordered by date and then by name;
 *   * the first file of a date gets `000000`, the second `000001`, and so on.
 *
 * The result is the version the CLI would have recorded had the files been
 * named this way from the start.
 */
object Migrations {
    /** A dated migration file name: `2026-10-07-sync_schema.sql`. */
    private val MIGRATION_NAME = Regex("""^([0-9]{4}-[0-9]{2}-[0-9]{2})-(.+).sql$""")

    /** The repository's own migration files. */
    val directory: Path =
        Path.of(
            System.getProperty("supabase.migrations.dir")
                ?: error(
                    "supabase.migrations.dir is not set — the test task declares it; see " +
                        "integration-tests/build.gradle.kts",
                ),
        )

    /** The files that are migrations, in the order they are applied. */
    val files: List<Path> =
        directory
            .toFile()
            .listFiles { file -> file.isFile && MIGRATION_NAME.matches(file.name) }
            ?.map { it.toPath() }
            ?.sortedBy { it.name }
            ?: error("the migrations directory holds no files: $directory")

    init {
        // An empty list is not an answer: it means the directory holds no file
        // whose name this module recognises, and a suite that applies nothing
        // and asserts nothing is a green gate with no evidence behind it.
        require(files.isNotEmpty()) {
            "the migrations directory holds no file named like a migration: $directory"
        }
    }

    /**
     * The version the CLI records for a migration file — the digits in its
     * work-directory name.
     */
    fun versionOf(file: Path): String = cliName(file).substringBefore('_')

    /**
     * Builds a work directory the CLI can read.
     *
     * The directory holds one symlink per migration file, named the way the
     * CLI names migrations. A file whose content has to differ from the
     * repository's is written out instead of linked — see
     * [writeWorkDirectoryWith].
     */
    fun writeWorkDirectory(
        root: Path,
        files: List<Path> = this.files,
    ): Path {
        val migrations = root.resolve("supabase").resolve("migrations")
        migrations.createDirectories()
        files.forEach { file ->
            val link = migrations.resolve(cliName(file))
            Files.createSymbolicLink(link, file.toAbsolutePath())
        }
        return root
    }

    /**
     * Builds a work directory in which one migration file has a different
     * content: the content of the file BEFORE it was repaired.
     *
     * The point of the upgrade test is that the previous version of the file
     * failed and the current one does not. Writing the previous version out
     * — as the current file with one signature changed — keeps the test
     * honest: the bytes are the repository's bytes, and the difference is the
     * one the repair made.
     */
    fun writeWorkDirectoryWith(
        root: Path,
        files: List<Path>,
        changed: Map<Path, String>,
    ): Path {
        val migrations = root.resolve("supabase").resolve("migrations")
        migrations.createDirectories()
        files.forEach { file ->
            val target = migrations.resolve(cliName(file))
            val content = changed[file]
            if (content == null) {
                Files.createSymbolicLink(target, file.toAbsolutePath())
            } else {
                target.writeText(content)
            }
        }
        return root
    }

    /** The name the CLI gives a migration file. */
    fun cliName(file: Path): String {
        val match = MIGRATION_NAME.matchEntire(file.name) ?: error("not a migration file: ${file.name}")
        val date = match.groupValues[1].replace("-", "")
        val order = files.indexOf(file)
        require(order >= 0) { "the migration file is not one of the repository's: ${file.name}" }
        val sameDay = files.take(order).count { it.name.startsWith(match.groupValues[1]) }
        return "${date}${sameDay.toString().padStart(6, '0')}_${match.groupValues[2]}.sql"
    }

    /** The migration file the repository calls [name]. */
    fun fileNamed(name: String): Path =
        files.firstOrNull { it.name == name }
            ?: error("the repository holds no migration file called $name")

    /** The content of a migration file. */
    fun contentOf(file: Path): String = file.readText()

    /**
     * The content of the sync file as it was BEFORE the repair.
     *
     * It is the repository's own file with one thing changed: the grant names
     * the two-argument signature the file does not create. That is the whole
     * difference between the two versions, and the difference is what the
     * repair was — so the file that fails is the file the repository had, not
     * a file somebody wrote for a test.
     */
    fun previousSyncSchemaContent(): String =
        fileNamed(SYNC_SCHEMA)
            .readText()
            .replace(
                "sync_events_since(bigint, integer, text)",
                "sync_events_since(bigint, integer)",
            )

    /** The file that carries the sync schema. */
    const val SYNC_SCHEMA = "2026-10-07-sync_schema.sql"

    /** The file that carries the backup bucket and its policies. */
    const val BUCKET = "2026-10-24-backup_storage_bucket.sql"
}
