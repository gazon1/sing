package com.singularity.todo.integration

import java.nio.file.Files
import java.nio.file.Path
import java.time.DateTimeException
import java.time.LocalDate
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
    /**
     * A dated migration file name: `2026-10-07-sync_schema.sql`.
     *
     * The pattern is strict on purpose: the suffix is an escaped `\.sql` and
     * not a dot that matches anything, and the date is four digits, two
     * digits, two digits. A file that does not fit is refused by name — a
     * migration the suite cannot recognise is a migration the suite does not
     * apply, and a suite that does not apply a migration cannot claim that
     * the migrations of the repository work.
     */
    private val MIGRATION_NAME = Regex("""^([0-9]{4})-([0-9]{2})-([0-9]{2})-(.+)\.sql$""")

    /** The repository's own migration files. */
    val directory: Path by lazy {
        Path.of(
            System.getProperty("supabase.migrations.dir")
                ?: error(
                    "supabase.migrations.dir is not set — the test task declares it; see " +
                        "integration-tests/build.gradle.kts",
                ),
        )
    }

    /**
     * The root of the repository the migrations come from.
     *
     * The history of a file is read with `git show`, and `git show` is a
     * command of the repository — so the command runs in the repository, and
     * the repository is the directory the migrations directory lives in.
     */
    val repositoryRoot: Path by lazy { directory.parent.parent.parent }

    /** The files that are migrations, in the order they are applied. */
    val files: List<Path> by lazy { migrationFilesOf(directory) }

    /** The version the CLI records for every migration, in the same order. */
    val versions: List<String> by lazy { versionsOf(files) }

    /**
     * The migrations of a directory, in the order they are applied.
     *
     * EVERY SQL file of the directory has to be a migration: a file that is
     * not one is refused by name, and the refusal is the point. A suite that
     * quietly drops a file it does not recognise applies a chain that is not
     * the chain of the repository — and it compares the result with the
     * files it kept, so the comparison agrees with itself and says nothing
     * about the file it dropped.
     *
     * The order is the order the CLI applies the files in: by date, and by
     * name within one date.
     */
    internal fun migrationFilesOf(directory: Path): List<Path> {
        val sqlFiles =
            Files.newDirectoryStream(directory).use { stream ->
                stream
                    .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".sql") }
                    .map { it.toAbsolutePath() }
                    .sortedBy { it.fileName.toString() }
                    .toList()
            }
        if (sqlFiles.isEmpty()) {
            // An empty list is not an answer: it means the directory holds no
            // file at all, and a suite that applies nothing and asserts
            // nothing is a green gate with no evidence behind it.
            error("the migrations directory holds no SQL file: $directory")
        }
        // Every file is checked before any of them is used, so that the
        // refusal names the file that caused it.
        sqlFiles.forEach { file -> dateDigitsOf(file) }
        val ordered = sqlFiles.sortedWith(compareBy({ dateDigitsOf(it) }, { it.fileName.toString() }))
        checkNoVersionCollisions(versionsOf(ordered))
        return ordered
    }

    /**
     * The version the CLI records for every file, in the order of the files.
     *
     * The version is the date and the place of the file in the order of its
     * day: `20261007` and `000000` for the first file of that date,
     * `000001` for the second. It is stable across runs, and it is the
     * version the CLI would have recorded had the files been named this way
     * from the start.
     */
    internal fun versionsOf(files: List<Path>): List<String> =
        files.mapIndexed { index, file ->
            val date = dateDigitsOf(file)
            val sameDay = files.take(index).count { dateDigitsOf(it) == date }
            date + sameDay.toString().padStart(VERSION_INDEX_DIGITS, '0')
        }

    /**
     * The check that no two migrations are recorded under the same version.
     *
     * The history table holds a version once, and the CLI applies a file
     * under the version its name carries — so two files with one version are
     * one file as far as the CLI is concerned, and the second one is applied
     * under a version that is already in the history.
     *
     * The numbering cannot produce such a pair — the index within a day
     * makes every version of a day its own — and the check is here to say so
     * if that ever changes, rather than to leave it to the CLI to fail on.
     */
    internal fun checkNoVersionCollisions(versions: List<String>) {
        val collisions = versions.groupBy { it }.filterValues { it.size > 1 }.keys
        if (collisions.isNotEmpty()) {
            error(
                "two migrations would be recorded under the same CLI version: " +
                    collisions.sorted().joinToString(", ") +
                    " — the history table holds a version once",
            )
        }
    }

    /**
     * The digits of the date of a migration file.
     *
     * The name has to fit the pattern AND the date has to be a date: a file
     * called `2026-13-07-thing.sql` is not a migration of this repository,
     * and the version it would produce is a version nobody applied.
     */
    private fun dateDigitsOf(file: Path): String {
        val name = file.fileName.toString()
        val match =
            MIGRATION_NAME.matchEntire(name)
                ?: error(
                    "the migrations directory holds a file that is not named like a " +
                        "migration: $name (in ${file.parent}) — every SQL file there has " +
                        "to be a migration the suite applies",
                )
        val year = match.groupValues[1].toInt()
        val month = match.groupValues[2].toInt()
        val day = match.groupValues[3].toInt()
        try {
            LocalDate.of(year, month, day)
        } catch (invalid: DateTimeException) {
            throw IllegalStateException(
                "the migration file $name carries a date that is not a date: $year-$month-$day",
                invalid,
            )
        }
        // The groups are the digits already: four of a year, two of a month,
        // two of a day.
        return match.groupValues[1] + match.groupValues[2] + match.groupValues[3]
    }

    /**
     * The version the CLI records for a migration file — the digits in its
     * work-directory name.
     */
    fun versionOf(file: Path): String {
        val index = files.indexOf(file)
        require(index >= 0) { "the migration file is not one of the repository's: ${file.fileName}" }
        return versions[index]
    }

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
     * — as the current file with the two statements the repair changed
     * replaced by the ones the repository had before it — keeps the test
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
        val index = files.indexOf(file)
        require(index >= 0) { "the migration file is not one of the repository's: ${file.fileName}" }
        val name =
            MIGRATION_NAME.matchEntire(file.fileName.toString())?.groupValues?.get(4)
                ?: error("not a migration file: ${file.fileName}")
        return "${versions[index]}_$name.sql"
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
     * The repair was two statements: the grants named a signature the file
     * does not create. The file as it was is therefore the file as it is with
     * those two statements replaced by the ones the repository had before the
     * repair — and those two statements are READ FROM THE HISTORY, so the
     * file that fails is a file the repository HAD and not a file somebody
     * wrote for a test.
     *
     * ONLY the two grants are replaced. The revoke of the feed is not part of
     * the repair: it names the signature the file creates, and a replacement
     * of the signature would break the revoke too. The file that failed would
     * then be a file nobody ever had, and the failure it produced would not
     * be the failure the repair was about.
     *
     * Every replacement is counted: a grant that was not replaced, or a
     * statement that was replaced twice, is a file that is not the file this
     * test claims it is — and the claim is the whole point of the test.
     */
    fun previousSyncSchemaContent(): String {
        val current = fileNamed(SYNC_SCHEMA).readText()
        val historical =
            GitHistory.contentAt(
                PRE_FIX_COMMIT,
                "$MIGRATIONS_DIRECTORY/$SYNC_SCHEMA",
                repositoryRoot,
            )
        val brokenByRole = feedGrants(historical).associateBy { roleOf(it) }
        val currentGrants = feedGrants(current)
        require(currentGrants.size == 2 && brokenByRole.size == 2) {
            "the feed is granted to ${currentGrants.size} roles now and to " +
                "${brokenByRole.size} roles before the repair — the file as it was is not the " +
                "file this test knows"
        }
        currentGrants.forEach { grant ->
            require(current.lines().count { it == grant } == 1) {
                "the grant of the feed to ${roleOf(grant)} is not in the file exactly once — " +
                    "the file as it was cannot be told from the file as it is"
            }
        }
        var replaced = 0
        val lines =
            current.lines().map { line ->
                val role = roleOf(line)
                if (role == null) {
                    line
                } else {
                    val broken = brokenByRole[role]
                    if (broken == null) {
                        line
                    } else {
                        replaced++
                        broken
                    }
                }
            }
        require(replaced == 2) {
            "$replaced of the two grants of the feed were replaced — the file as it was is not " +
                "the file with the two broken grants"
        }
        val previous = lines.joinToString("\n")
        require(previous.contains(FEED_REVOKE)) {
            "the file as it was lost the revoke of the feed — the repair was about the grants, " +
                "and a file without the revoke is a file nobody ever had"
        }
        return previous
    }

    /** The grants of the feed, one line each. */
    private fun feedGrants(content: String): List<String> =
        content.lines().filter { line -> line.startsWith(FEED_GRANT) }

    /** The role a grant of the feed names, when the line is such a grant. */
    private fun roleOf(line: String): String? {
        if (!line.startsWith(FEED_GRANT)) return null
        val role = line.removePrefix(FEED_GRANT).substringAfterLast(" to ").removeSuffix(";")
        return role.takeIf { it.isNotBlank() }
    }

    /** The file that carries the sync schema. */
    const val SYNC_SCHEMA = "2026-10-07-sync_schema.sql"

    /** Where the migrations live, in the repository. */
    const val MIGRATIONS_DIRECTORY = "infra/supabase/migrations"

    /**
     * The commit whose parent held the file as it was before the repair.
     *
     * The repair is the commit that gave the grants the signature the file
     * creates — and this is the commit BEFORE it, so the file at this commit
     * is the file that failed. It is named by its hash because the history of
     * a repository does not change: the commit that failed is a fact, and a
     * fact can be named.
     */
    const val PRE_FIX_COMMIT = "d21db7a9a5d70bd99cbfdaecbcea94afe7544297"

    /** The beginning of a grant of the feed. */
    private const val FEED_GRANT = "grant execute on function public.sync_events_since("

    /** The revoke of the feed, with the signature the file creates. */
    private const val FEED_REVOKE =
        "revoke all on function public.sync_events_since(bigint, integer, text) " +
            "from public, anon, authenticated;"

    /** The file that carries the backup bucket and its policies. */
    const val BUCKET = "2026-10-24-backup_storage_bucket.sql"

    /** How many digits the place of a file within its day takes. */
    private const val VERSION_INDEX_DIGITS = 6
}
