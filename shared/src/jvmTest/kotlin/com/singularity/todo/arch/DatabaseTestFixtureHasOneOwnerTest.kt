package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The test database has one owner.
 *
 * ## What the rule is
 *
 * Every JVM test that needs a real database takes it from `DatabaseTestFixture`:
 * the fixture decides whether the database lives in memory or in a file, it owns
 * the temporary directory, and it closes what it opened. A test file that opens
 * a database on its own is a second answer to "what does a test database look
 * like" — and those answers drifted: some used a temp file and some did not,
 * some closed the database and some did not, and one file left a directory
 * behind on every run.
 *
 * So the rule is not "the tests must be tidy". It is "there is exactly one
 * place where a test database is created, and it is the fixture".
 *
 * ## How the rule is checked
 *
 * Lexically, over the sources this module's JVM tests run: `jvmTest` and
 * `commonTest` (the latter executes inside `:shared:jvmTest`, so a DB opened
 * there is the same duplication this rule forbids). A check that cannot fail
 * reports success having checked nothing, so the check has a positive control:
 * the fixture itself does everything the rule forbids, and it is the one file
 * allowed to.
 *
 * The exemption is pinned to the owner's path, not its name: a second copy of
 * `DatabaseTestFixture.kt` in another package is a copy, which is exactly what
 * this rule must report. Neither rule depends on how the code spells a path —
 * the database reference is what makes a temporary directory a *database*
 * directory, so renaming the file inside it does not hide it.
 *
 * The scan reads the sources rather than the compiled classes on purpose — the
 * rule is about where a decision is written down, and a decision that is
 * written down in a test file is the thing being looked for.
 *
 * ## Why the matcher resolves names
 *
 * The rule is about the **seam** a file opens a database through, not about one
 * spelling of it. `AppDatabaseFactory.build(…)` is the production seam, but a
 * file that imports it under another name — `import …AppDatabaseFactory as
 * Factory`, or `import …AppDatabaseFactory.build as openDatabase` — reaches the
 * same seam through a name the rule has never heard of. So the file is read for
 * the names its own imports bind the seams to, and the rule asks what the file
 * *calls* under those names.
 *
 * The one legitimate exception is the migration list the factory exposes:
 * `AppDatabaseFactory.manualMigrations` is a read of a list, not an opening of a
 * database, and the rule must not report it.
 */
@Tag("fast")
class DatabaseTestFixtureHasOneOwnerTest {
    /** The one file allowed to open a database and to own a temporary directory. */
    private val ownerPath = "core/database/DatabaseTestFixture.kt"

    /** This file: it names what it forbids, so it cannot be held to it. */
    private val guardPath = "arch/DatabaseTestFixtureHasOneOwnerTest.kt"

    /** The factory that opens a database. */
    private val factoryName = "AppDatabaseFactory"

    /** The one member of the factory that opens no database: the list it registers. */
    private val readOnlyMember = "manualMigrations"

    /** The functions that open a database wherever they are called. */
    private val openingFunctions = listOf("buildInMemoryAppDatabase", "createSqlDriver")

    /** Room's builders: what matters is the builder, not the receiver holding it. */
    private val roomBuilders = Regex("""\b(databaseBuilder|inMemoryDatabaseBuilder)\s*(<[^>]*>)?\s*\(""")

    /** An import line: the path it names and the name the file calls it by. */
    private val importStatement = Regex("""(?m)^\s*import\s+([\w.]+)(?:\s+as\s+(\w+))?\s*$""")

    /** One import: the path it names and the name the file calls it by. */
    private data class Import(val path: String, val localName: String) {
        /** The member of the package the import names. */
        val member: String get() = path.substringAfterLast('.')
    }

    @Test
    fun `there is exactly one DatabaseTestFixture, at the owner path`() {
        val copies =
            testSources
                .map { it.first }
                .filter { it.name == "DatabaseTestFixture.kt" }

        assertEquals(
            1,
            copies.size,
            "a copy of the fixture is a second owner — only $ownerPath may exist: ${copies.map { it.path }}",
        )
        assertTrue(copies.single().isAt(ownerPath), "the fixture moved away from $ownerPath")
    }

    @Test
    fun `no test file opens a database outside the fixture`() {
        val offenders =
            exemptableSources()
                .filter { source -> opensADatabase(source.second) }
                .map { it.first.name }

        assertTrue(
            offenders.isEmpty(),
            "These files open a database themselves. Every test database comes from " +
                "DatabaseTestFixture — the fixture decides whether the database is in " +
                "memory or on disk, owns the temporary directory and closes what it " +
                "opened: $offenders",
        )
    }

    @Test
    fun `no test file manages a temporary database directory outside the fixture`() {
        val offenders =
            exemptableSources()
                .filter { source ->
                    temporaryDirectoryWork.containsMatchIn(source.second) &&
                        databaseReference.containsMatchIn(source.second)
                }.map { it.first.name }

        assertTrue(
            offenders.isEmpty(),
            "These files create or delete a temporary directory that holds a database. " +
                "The fixture owns that directory — a file that manages it is a file " +
                "that can leave it behind: $offenders",
        )
    }

    @Test
    fun `the fixture itself does what the rule forbids elsewhere`() {
        // The positive control. Without it the rules above could pass over an
        // empty tree, or over matchers that no longer match anything — a gate
        // that cannot fail is not a gate.
        val fixture =
            testSources.firstOrNull { it.first.isAt(ownerPath) }
                ?: error("$ownerPath is missing — the tests have no owner")

        assertTrue(
            opensADatabase(fixture.second),
            "no opening matcher matched the fixture — the rule cannot fail",
        )
        assertTrue(
            temporaryDirectoryWork.containsMatchIn(fixture.second) &&
                databaseReference.containsMatchIn(fixture.second),
            "the temporary-directory rule cannot match the fixture — it cannot fail there either",
        )
    }

    @Test
    fun `the matcher follows the seam, not one spelling of it`() {
        // The positive control for the matcher itself. A matcher that knew only
        // `AppDatabaseFactory.build(` would be bypassed by an aliased import; a
        // matcher that named the factory without an exception would report the
        // one legitimate read.
        val plainOpening =
            """
            import com.singularity.todo.core.database.AppDatabaseFactory

            fun open(path: String) = AppDatabaseFactory.build(path)
            """.trimIndent()
        val aliasedOpening =
            """
            import com.singularity.todo.core.database.AppDatabaseFactory as Factory

            fun open(path: String) = Factory.build(path)
            """.trimIndent()
        val aliasedMemberOpening =
            """
            import com.singularity.todo.core.database.AppDatabaseFactory.build as openDatabase

            fun open(path: String) = openDatabase(path)
            """.trimIndent()
        val aliasedSeamOpening =
            """
            import com.singularity.todo.core.database.buildInMemoryAppDatabase as openDatabase

            fun open(driver: SQLiteDriver) = openDatabase(driver)
            """.trimIndent()
        val aliasedRoomBuilder =
            """
            import androidx.room3.Room as R

            fun open(name: String) = R.databaseBuilder<AppDatabase>(name)
            """.trimIndent()
        val aliasedRead =
            """
            import com.singularity.todo.core.database.AppDatabaseFactory as Factory

            fun migrations() = Factory.manualMigrations
            """.trimIndent()
        val plainRead =
            """
            fun migrations() = AppDatabaseFactory.manualMigrations
            """.trimIndent()
        val plainImport =
            """
            import com.singularity.todo.core.database.AppDatabaseFactory
            """.trimIndent()

        assertTrue(
            opensADatabase(plainOpening),
            "the production seam opens a database — the matcher does not see it",
        )
        assertTrue(
            opensADatabase(aliasedOpening),
            "an aliased import hides the opening from a matcher that knows one spelling of the call",
        )
        assertTrue(
            opensADatabase(aliasedMemberOpening),
            "an aliased import of a member of the factory hides the opening",
        )
        assertTrue(
            opensADatabase(aliasedSeamOpening),
            "an aliased import of a seam that opens a database hides the opening",
        )
        assertTrue(
            opensADatabase(aliasedRoomBuilder),
            "Room's builder opens a database whatever the receiver is called",
        )
        assertTrue(
            !opensADatabase(aliasedRead),
            "reading the migration list through an alias opens no database — the matcher reports it anyway",
        )
        assertTrue(
            !opensADatabase(plainRead),
            "reading the migration list opens no database — the matcher reports it anyway",
        )
        assertTrue(
            !opensADatabase(plainImport),
            "an import binds the factory, it does not open a database — the matcher reports it anyway",
        )
    }

    /** Every Kotlin file of this module's JVM test run: `jvmTest` and `commonTest`. */
    private val testSources: List<Pair<File, String>> by lazy {
        listOf(SourceScan.jvmTestSourcesRoot(), SourceScan.commonTestSourcesRoot())
            .flatMap { root ->
                root
                    .walkTopDown()
                    .filter { it.isFile && it.name.endsWith(".kt") }
                    .toList()
            }.map { it to KotlinText.stripComments(it.readText()) }
    }

    private fun exemptableSources(): List<Pair<File, String>> =
        testSources.filterNot { it.first.isAt(ownerPath) || it.first.isAt(guardPath) }

    /** What manages a temporary directory. */
    private val temporaryDirectoryWork =
        Regex("""\b(createTempDirectory|createTempFile|deleteRecursively)\b""")

    /** What makes a temporary directory a database directory, whatever it is named. */
    private val databaseReference =
        Regex("""\b(AppDatabase|DatabaseTestFixture|AppDatabaseFactory|databaseBuilder|createSqlDriver)\b""")

    /** The imports of the file: the path each names, and the name the file calls it. */
    private fun importsOf(source: String): List<Import> =
        importStatement
            .findAll(source)
            .map { match ->
                val path = match.groupValues[1]
                Import(path, match.groupValues[2].ifEmpty { path.substringAfterLast('.') })
            }.toList()

    /**
     * Whether the source opens a database: it calls a seam that opens one, under whatever
     * name its imports bind that seam to.
     *
     * The imports are read first and the code that follows is read second, so the question
     * is the same whatever the file calls the seam: `AppDatabaseFactory.build(` and
     * `Factory.build(` after `import …AppDatabaseFactory as Factory` are one opening under
     * two names.
     */
    private fun opensADatabase(source: String): Boolean {
        val imports = importsOf(source)
        val code = source.replace(importStatement, "")

        // The factory itself: reached through its own name or through an alias.
        val factoryNames =
            imports
                .filter { it.member == factoryName }
                .map { it.localName } + factoryName
        val opensThroughTheFactory =
            factoryNames.any { name ->
                Regex("""\b${Regex.escape(name)}\s*(?:\.\s*build|::\s*build)""").containsMatchIn(code)
            }

        // A seam the file binds to a name of its own: a member of the factory, or one of the
        // functions that opens a database. The functions are also looked for under their own
        // names: a file in the seam's own package calls it without an import.
        val boundNames =
            imports
                .filter { import ->
                    import.member in openingFunctions ||
                        (import.path.contains(".$factoryName.") && import.member != readOnlyMember)
                }.map { it.localName }
        val opensThroughASeam =
            (boundNames + openingFunctions).any { name ->
                Regex("""\b${Regex.escape(name)}\s*\(""").containsMatchIn(code) &&
                    !declaresFunction(code, name)
            }

        return opensThroughTheFactory || opensThroughASeam || roomBuilders.containsMatchIn(code)
    }

    /** Whether the file declares a function of that name itself — then the call is its own. */
    private fun declaresFunction(
        code: String,
        name: String,
    ): Boolean = Regex("""\bfun\s+${Regex.escape(name)}\s*\(""").containsMatchIn(code)

    private fun File.isAt(relativePath: String): Boolean =
        path.replace(File.separatorChar, '/').endsWith("/$relativePath")
}
