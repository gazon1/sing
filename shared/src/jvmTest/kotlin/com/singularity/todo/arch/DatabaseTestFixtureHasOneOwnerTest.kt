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
 * the fixture decides whether the database lives in memory or in a file, it owns the
 * temporary directory, and it closes what it opened. A test file that opens a
 * database on its own is a second answer to "what does a test database look like"
 * — and those answers drifted: some used a temp file and some did not, some closed
 * the database and some did not, and one file left a directory behind on every run.
 *
 * So the rule is not "the tests must be tidy". It is "there is exactly one place
 * where a test database is created, and it is the fixture".
 *
 * ## What the rule checks
 *
 * Three things, over the sources this module's JVM tests run: `jvmTest` and
 * `commonTest` (the latter executes inside `:shared:jvmTest`, so a database opened
 * there is the same duplication this rule forbids).
 *
 * 1. there is exactly one `DatabaseTestFixture.kt`, and it is at the owner path;
 * 2. no other file opens a database — it calls none of the seams that open one.
 * 3. no other file manages the temporary directory of a database it knows: it binds
 *    a seam that opens one and creates or deletes a directory of its own.
 *
 * The opening is read from the syntax tree ([DatabaseOpeningScanner]), not from the
 * text: a name in a comment is not a call, and a call behind an alias or behind a
 * fully qualified name is a call. The seam is resolved through the file's imports and
 * through its own package, so a helper of the same name is not mistaken for the seam;
 * an object imported under another name is still that object, a member of an opening
 * object imported on its own is still that member, and a local that holds the object
 * is still the object — and so is a local that holds a local that holds it. A
 * receiver opens too: a call on an extension receiver of the
 * opening type opens, and so does the call that uses that receiver implicitly.
 * A declaration of the same name shadows the seam only where it stands — in the class
 * it is a member of, in the function it is a local of — so a helper in a nested class
 * does not hide the seam in an unrelated scope, and a helper declared inside a lambda
 * does not hide it outside that lambda.
 *
 * A **reference** that is handed away counts as an opening: the scanner cannot see
 * whether the receiver of `run(::createSqlDriver)` calls it, so a reference that
 * leaves the file — as an argument, as the value a function returns, or under a name
 * somebody uses — opens. A
 * reference nobody uses opens nothing.
 *
 * A check that cannot fail reports success having checked nothing, so the fixture
 * itself does everything the rule forbids, and the controls below pin what the
 * scanner sees and what it does not.
 *
 * ## What the rule cannot see
 *
 * An import that is never used, and a reference bound to a name nobody uses, open
 * nothing *here*. The rule does not forbid those shapes: a gate that reports a file
 * for a shape it cannot judge is a gate nobody keeps.
 *
 * The rule says nothing either about a temporary directory that holds no database,
 * or about a database opened through a seam this scanner does not know.
 *
 * The directory rule asks for a **binding** of a seam — an import, an alias import, a
 * star import, or the file's own package — and not for a mention of the word
 * "database" anywhere in the text. A comment that names the seam, and a fake that
 * is called `FakeAppDatabase`, bind no seam: they are not a second owner of a
 * directory.
 *
 * The exemption is pinned to the owner's own file — source set and package path
 * together, not a path suffix: a copy of the fixture in another package is a copy,
 * which is exactly what this rule must report, and a copy of this guard under
 * `commonTest` is a second guard, which is not this file and is not exempt.
 */
@Tag("fast")
class DatabaseTestFixtureHasOneOwnerTest {
    /** The source set this module's JVM test run executes; the other one is `commonTest`. */
    private val jvmTestSet = "jvmTest"

    /** The source set that compiles into the JVM test run rather than into a platform test. */
    private val commonTestSet = "commonTest"

    /** The one file allowed to open a database. */
    private val ownerPath = "$jvmTestSet/core/database/DatabaseTestFixture.kt"

    /** This file: it names what it forbids, so it cannot be held to it. */
    private val guardPath = "$jvmTestSet/arch/DatabaseTestFixtureHasOneOwnerTest.kt"

    @Test
    fun `there is exactly one DatabaseTestFixture, at the owner path`() {
        val copies = testSources.filter { it.file.name == "DatabaseTestFixture.kt" }

        assertEquals(
            1,
            copies.size,
            "a copy of the fixture is a second owner — only $ownerPath may exist: ${copies.map { it.file.path }}",
        )
        assertTrue(copies.single().isTheOwner(), "the fixture moved away from $ownerPath")
    }

    @Test
    fun `the exemption is pinned to the source set, not to the path alone`() {
        // The guard's own documentation says a copy of it under `commonTest` is a
        // second guard, not this one. A path that does not carry the source set
        // cannot tell the two apart.
        assertTrue(
            !isExempt("$commonTestSet/arch/DatabaseTestFixtureHasOneOwnerTest.kt", guardPath),
            "a copy of the guard under $commonTestSet is exempt from the rule it guards",
        )
        assertTrue(
            !isExempt("$commonTestSet/core/database/DatabaseTestFixture.kt", ownerPath),
            "a copy of the fixture under $commonTestSet owns the database twice",
        )
        assertTrue(isExempt(guardPath, guardPath), "the guard is not exempt from its own rule")
    }

    @Test
    fun `no test file opens a database outside the fixture`() {
        val offenders = offendersIn(testSources)

        assertTrue(
            offenders.isEmpty(),
            "These files open a database themselves. Every test database comes from " +
                "DatabaseTestFixture — the fixture decides whether the database is in " +
                "memory or on disk, owns the temporary directory and closes what it " +
                "opened: $offenders",
        )
    }

    @Test
    fun `no test file manages the temporary directory of a database outside the fixture`() {
        val offenders = directoryOffendersIn(testSources)

        assertTrue(
            offenders.isEmpty(),
            "These files manage a temporary directory beside a database they know. The " +
                "fixture owns that directory — a file that manages it is a file that can " +
                "leave it behind: $offenders",
        )
    }

    @Test
    fun `the rule reports a file that manages the directory of a database`() {
        // The rule's own pipeline, on a file that is not the fixture: the directory
        // work and the seam binding are the ones the gate runs. Without this, a rule
        // that looked at nothing would pass the rule above.
        val offender =
            TestFile(
                file = File("OtherDatabaseDirectoryTest.kt"),
                location = "$jvmTestSet/core/database/OtherDatabaseDirectoryTest.kt",
                source =
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver
                    import java.nio.file.Files

                    fun ownDirectory() {
                        val directory = Files.createTempDirectory("database-test-")
                        directory.toFile().deleteRecursively()
                        createSqlDriver()
                    }
                    """.trimIndent(),
            )

        assertTrue(
            directoryOffendersIn(listOf(offender)).isNotEmpty(),
            "the rule does not report a file that manages the directory of a database — the gate cannot fail",
        )
    }

    @Test
    fun `the rule reports a file that opens a database outside the fixture`() {
        // The rule's own pipeline, on a file that is not the fixture: the exemption
        // and the offender detection are the ones the gate runs. Without this, a
        // pipeline that looked at nothing would pass the rule above.
        val offender =
            TestFile(
                file = File("OtherDatabaseTest.kt"),
                location = "$jvmTestSet/core/database/OtherDatabaseTest.kt",
                source =
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open() = createSqlDriver()
                    """.trimIndent(),
            )

        assertTrue(
            offendersIn(listOf(offender)).isNotEmpty(),
            "the rule does not report a file that opens a database itself — the gate cannot fail",
        )
    }

    @Test
    fun `the fixture itself opens a database — the rule can fail`() {
        // The positive control. Without it the rule above could pass over an empty
        // tree, or over a scanner that matches nothing — a gate that cannot fail is
        // not a gate.
        val fixture =
            testSources.firstOrNull { it.isTheOwner() } ?: error("$ownerPath is missing — the tests have no owner")

        assertTrue(
            DatabaseOpeningScanner.openingsIn(fixture.source, fixture.file.name).isNotEmpty(),
            "no opening matched the fixture — the rule cannot fail",
        )
        assertTrue(
            DatabaseOpeningScanner.managesTemporaryDirectory(fixture.source, fixture.file.name),
            "the fixture manages no directory — the directory rule cannot fail",
        )
        assertTrue(
            DatabaseOpeningScanner.bindsDatabaseSeam(fixture.source, fixture.file.name),
            "the fixture binds no seam — the directory rule cannot fail",
        )
    }

    @Test
    fun `the scanner sees an opening under every spelling of a function seam`() {
        // The positive control for the scanner itself: a scanner that knew one
        // spelling would be bypassed by the next one.
        assertSeesAnOpening(
            "the driver seam" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun open() = createSqlDriver()
                """.trimIndent(),
            "the driver seam under an alias" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver as driver

                fun open() = driver()
                """.trimIndent(),
            "the driver seam fully qualified" to
                """
                fun open() = com.singularity.todo.core.database.contract.createSqlDriver()
                """.trimIndent(),
            "the driver seam through a star import" to
                """
                import com.singularity.todo.core.database.contract.*

                fun open() = createSqlDriver()
                """.trimIndent(),
            "the driver seam in the file's own package" to
                """
                package com.singularity.todo.core.database.contract

                fun open() = createSqlDriver()
                """.trimIndent(),
            "the in-memory seam" to
                """
                import com.singularity.todo.core.database.buildInMemoryAppDatabase

                fun open(driver: SQLiteDriver) = buildInMemoryAppDatabase(driver)
                """.trimIndent(),
            "the in-memory seam under an alias" to
                """
                import com.singularity.todo.core.database.buildInMemoryAppDatabase as inMemory

                fun open(driver: SQLiteDriver) = inMemory(driver)
                """.trimIndent(),
            "the in-memory seam fully qualified" to
                """
                fun open(driver: SQLiteDriver) = com.singularity.todo.core.database.buildInMemoryAppDatabase(driver)
                """.trimIndent(),
            "the in-memory seam through a star import" to
                """
                import com.singularity.todo.core.database.*

                fun open(driver: SQLiteDriver) = buildInMemoryAppDatabase(driver)
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees an opening under every spelling of an object seam`() {
        assertSeesAnOpening(
            "the factory" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(driver: SQLiteDriver, path: String) = AppDatabaseFactory.build(driver, path)
                """.trimIndent(),
            "the factory in its own package" to
                """
                package com.singularity.todo.core.database

                fun open(driver: SQLiteDriver, path: String) = AppDatabaseFactory.build(driver, path)
                """.trimIndent(),
            "the factory under an alias" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory as Factory

                fun open(driver: SQLiteDriver, path: String) = Factory.build(driver, path)
                """.trimIndent(),
            "Room's builder" to
                """
                import androidx.room3.Room

                fun open(context: Context) = Room.databaseBuilder<AppDatabase>(context, "tasks.db").build()
                """.trimIndent(),
            "Room's builder under an alias" to
                """
                import androidx.room3.Room as DatabaseRoom

                fun open(context: Context) = DatabaseRoom.databaseBuilder<AppDatabase>(context, "tasks.db").build()
                """.trimIndent(),
            "Room's in-memory builder" to
                """
                import androidx.room3.Room

                fun open(context: Context) = Room.inMemoryDatabaseBuilder<AppDatabase>(context).build()
                """.trimIndent(),
            "Room's builder fully qualified" to
                """
                fun open(context: Context) = androidx.room3.Room.databaseBuilder<AppDatabase>(context, "tasks.db").build()
                """.trimIndent(),
            "Room's in-memory builder fully qualified" to
                """
                fun open(context: Context) = androidx.room3.Room.inMemoryDatabaseBuilder<AppDatabase>(context).build()
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees an opening through an imported member and through a holder`() {
        assertSeesAnOpening(
            "the factory's member imported on its own" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.build as openDatabase

                fun open(driver: SQLiteDriver, path: String) = openDatabase(driver, path)
                """.trimIndent(),
            "the factory's member imported on its own, under its own name" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.build

                fun open(driver: SQLiteDriver, path: String) = build(driver, path)
                """.trimIndent(),
            "the factory's members through a star import" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.*

                fun open(driver: SQLiteDriver, path: String) = build(driver, path)
                """.trimIndent(),
            "the factory through a star import of its package" to
                """
                import com.singularity.todo.core.database.*

                fun open(driver: SQLiteDriver, path: String) = AppDatabaseFactory.build(driver, path)
                """.trimIndent(),
            "the factory in a local" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(driver: SQLiteDriver, path: String) {
                    val factory = AppDatabaseFactory
                    return factory.build(driver, path)
                }
                """.trimIndent(),
            "the factory in a local behind another local" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(driver: SQLiteDriver, path: String) {
                    val factory = AppDatabaseFactory
                    val alias = factory
                    return alias.build(driver, path)
                }
                """.trimIndent(),
            "the factory behind a local of an aliased import" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory as Factory

                fun open(driver: SQLiteDriver, path: String) {
                    val factory = Factory
                    return factory.build(driver, path)
                }
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees the seam beside a helper of the same name in a nested class`() {
        assertSeesAnOpening(
            "the seam beside a nested helper of the same name" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                class Helper {
                    fun createSqlDriver(): FakeDriver = FakeDriver()
                }

                fun open() = createSqlDriver()
                """.trimIndent(),
            "the seam beside a helper of the same name in a nested class of a class" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                class Outer {
                    class Helper {
                        fun createSqlDriver(): FakeDriver = FakeDriver()
                    }

                    fun open() = createSqlDriver()
                }
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees an opening through an extension receiver`() {
        assertSeesAnOpening(
            "the factory through an extension receiver" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun AppDatabaseFactory.openForTest(driver: SQLiteDriver, path: String) = this.build(driver, path)
                """.trimIndent(),
            "the factory through an implicit extension receiver" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun AppDatabaseFactory.openForTest(driver: SQLiteDriver, path: String) = build(driver, path)
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees the seam after a helper declared inside a lambda`() {
        // The helper shadows the seam inside the lambda it is declared in, and only
        // there: the call outside the lambda is still the seam.
        assertSeesAnOpening(
            "the seam after a helper declared inside a lambda" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun open() {
                    run {
                        fun createSqlDriver(): FakeDriver = FakeDriver()
                        createSqlDriver()
                    }
                    createSqlDriver()
                }
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees the seam beside a helper declared in another method`() {
        // The helper is local to the method that declares it: the other method of
        // the same class still calls the seam.
        assertSeesAnOpening(
            "the seam beside a helper declared in another method" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                class Helper {
                    fun withHelper() {
                        fun createSqlDriver(): FakeDriver = FakeDriver()
                        createSqlDriver()
                    }

                    fun open() = createSqlDriver()
                }
                """.trimIndent(),
        )
    }

    @Test
    fun `the scanner sees an opening in a reference that is handed away`() {
        // Whether the receiver of `run(...)` calls the reference is not visible in
        // this file, so a reference that leaves the file is an opening.
        assertSeesAnOpening(
            "a reference handed to a call" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun open() = run(::createSqlDriver)
                """.trimIndent(),
            "a reference under a name somebody uses" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun open() {
                    val opener = ::createSqlDriver
                    return opener()
                }
                """.trimIndent(),
            "a reference a function returns" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun open() = ::createSqlDriver
                """.trimIndent(),
            "a reference a function returns in a block" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun open(): FakeDriver {
                    return ::createSqlDriver
                }
                """.trimIndent(),
        )
    }

    /**
     * Every spelling of the seam opens a database; a spelling the scanner misses
     * is a way around the rule.
     */
    private fun assertSeesAnOpening(vararg spellings: Pair<String, String>) {
        spellings.forEach { (what, source) ->
            assertTrue(
                DatabaseOpeningScanner.openingsIn(source).isNotEmpty(),
                "$what opens a database and the scanner does not see it — the rule cannot fail there",
            )
        }
    }

    @Test
    fun `the scanner reports nothing that opens nothing`() {
        // The other half of the control: a name in a comment is not a call, an
        // import that is never called opens nothing, the factory's list of
        // migrations is a read and not an opening.
        val notOpenings =
            listOf(
                "a name in a comment" to
                    """
                    /**
                     * The test opens a database with createSqlDriver().
                     */
                    fun open() = Unit
                    """.trimIndent(),
                "an import that is never called" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open() = Unit
                    """.trimIndent(),
                "the factory's list of migrations" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory

                    fun migrations() = AppDatabaseFactory.manualMigrations
                    """.trimIndent(),
            )

        assertSeesNoOpening(notOpenings)
    }

    @Test
    fun `the scanner reports nothing that a helper of the same name opens`() {
        // A helper of the same name is the file's own function and not the seam, and
        // it shadows the seam only where it stands.
        val notOpenings =
            listOf(
                "a helper of the same name" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    private fun createSqlDriver(): FakeDriver = FakeDriver()

                    fun open() = createSqlDriver()
                    """.trimIndent(),
                "a reference nobody calls" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    val opener = ::createSqlDriver
                    """.trimIndent(),
                "a helper of a nested class, called where it stands" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    class Helper {
                        fun createSqlDriver(): FakeDriver = FakeDriver()

                        fun open() = createSqlDriver()
                    }
                    """.trimIndent(),
                "a local that holds the factory and never calls it" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory

                    fun open() {
                        val factory = AppDatabaseFactory
                        return Unit
                    }
                    """.trimIndent(),
                "a local behind another local that holds the factory, and never calls it" to
                    """
                    import com.singularity.todo.core.database.AppDatabaseFactory

                    fun open() {
                        val factory = AppDatabaseFactory
                        val alias = factory
                        return Unit
                    }
                    """.trimIndent(),
                "a local of the same name as the seam" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open() {
                        val createSqlDriver = { FakeDriver() }
                        createSqlDriver()
                    }
                    """.trimIndent(),
                "a helper declared inside a lambda, called inside it" to
                    """
                    import com.singularity.todo.core.database.contract.createSqlDriver

                    fun open() {
                        run {
                            fun createSqlDriver(): FakeDriver = FakeDriver()
                            createSqlDriver()
                        }
                    }
                    """.trimIndent(),
            )

        assertSeesNoOpening(notOpenings)
    }

    /** Nothing here opens a database, so the scanner must report nothing. */
    private fun assertSeesNoOpening(shapes: List<Pair<String, String>>) {
        shapes.forEach { (what, source) ->
            assertTrue(
                DatabaseOpeningScanner.openingsIn(source).isEmpty(),
                "$what opens no database and the scanner reports it anyway — the rule forbids a shape it cannot judge",
            )
        }
    }

    /** One file of the test tree: the file, where it sits, and its source. */
    private data class TestFile(val file: File, val location: String, val source: String)

    /** Every Kotlin file of this module's JVM test run: `jvmTest` and `commonTest`. */
    private val testSources: List<TestFile> by lazy {
        scanSourceSets(
            listOf(
                jvmTestSet to SourceScan.jvmTestSourcesRoot(),
                commonTestSet to SourceScan.commonTestSourcesRoot(),
            ),
        )
    }

    /**
     * Every Kotlin file under the given roots, one entry per file.
     *
     * The roots come in pairs: the source set the file belongs to, and the directory
     * that holds it. The source set is part of the location, because the exemption
     * is pinned to it — a copy of the fixture under `commonTest` is a second owner,
     * not the one.
     */
    private fun scanSourceSets(roots: List<Pair<String, File>>): List<TestFile> =
        roots.flatMap { (sourceSet, root) ->
            root
                .walkTopDown()
                .filter { it.isFile && it.name.endsWith(".kt") }
                .toList()
                .map { file ->
                    TestFile(file, "$sourceSet/${file.pathInPackage()}", file.readText())
                }
        }

    /** The files that open a database themselves, and are neither the owner nor the guard. */
    private fun offendersIn(sources: List<TestFile>): List<String> =
        sources
            .filterNot { it.isTheOwner() || it.isTheGuard() }
            .map { source -> source to DatabaseOpeningScanner.openingsIn(source.source, source.file.name) }
            .filter { (_, openings) -> openings.isNotEmpty() }
            .map { (source, openings) -> "${source.file.name} opens $openings" }

    /**
     * The files that manage a temporary directory beside a database they know.
     *
     * The fixture owns the directory of a database. A file that binds the seam and
     * manages a directory of its own is mixing the two owners — and it is the file
     * that leaves the directory behind.
     */
    private fun directoryOffendersIn(sources: List<TestFile>): List<String> =
        sources
            .filterNot { it.isTheOwner() || it.isTheGuard() }
            .filter { source -> managesTheDirectoryOfADatabase(source) }
            .map { source -> source.file.name }

    /** Whether the file manages a temporary directory beside a database it binds. */
    private fun managesTheDirectoryOfADatabase(source: TestFile): Boolean =
        DatabaseOpeningScanner.managesTemporaryDirectory(source.source, source.file.name) &&
            DatabaseOpeningScanner.bindsDatabaseSeam(source.source, source.file.name)

    /** The one file that owns the test database. */
    private fun TestFile.isTheOwner(): Boolean = isExempt(location, ownerPath)

    /** This file — the guard itself, exempt from what it forbids. */
    private fun TestFile.isTheGuard(): Boolean = isExempt(location, guardPath)

    /**
     * Whether a location is the one file a rule exempts.
     *
     * The location carries the source set, so a copy of the fixture or of this
     * guard under another source set is a different file — and a copy of the
     * guard is a second guard, which no rule exempts.
     */
    private fun isExempt(
        location: String,
        exempt: String,
    ): Boolean = location == exempt

    /**
     * The path of the file inside the package it belongs to.
     *
     * The two test source roots are `…/kotlin` directories, so the package path is what
     * is left after `com/singularity/todo/` is cut off. Comparing that path exactly —
     * rather than matching a suffix of the absolute path — is what keeps a copy of the
     * guard under `commonTest` from being exempt: it is a different file, and a second
     * guard is not this one.
     */
    private fun File.pathInPackage(): String =
        path
            .replace(File.separatorChar, '/')
            .substringAfter("/com/singularity/todo/", missingDelimiterValue = path)
}
