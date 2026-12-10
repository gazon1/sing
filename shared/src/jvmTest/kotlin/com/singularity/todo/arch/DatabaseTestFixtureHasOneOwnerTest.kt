package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
 * The exemption is pinned to the owner's own file — source set and package path
 * together, not a path suffix: a copy of the fixture in another package is a copy,
 * which is exactly what this rule must report, and a copy of this guard under
 * `commonTest` is a second guard, which is not this file and is not exempt.
 *
 * The scan reads the sources rather than the compiled classes on purpose — the
 * rule is about where a decision is written down, and a decision that is
 * written down in a test file is the thing being looked for.
 *
 * ## What the rule cannot see
 *
 * The rule reads calls, not values. A reference counts as a call when the file
 * invokes it — `opener(path)`, `opener.invoke(path)`, `opener.let { it(path) }` —
 * and also when the file hands it to a call in the same expression,
 * `open(::createSqlDriver)` or `open(androidx.room3.Room::databaseBuilder)`:
 * the consumer receives the opener, and whether it calls it is not visible
 * here. A reference the file only keeps in a local and
 * names opens nothing — the file itself never calls it. An opening that happens
 * in another file the rule does not follow is a call it cannot see: it holds the
 * tree it reads, not the whole program. Every shape it does claim to catch, it
 * catches by the call — and the controls below are what say so.
 *
 * The temporary-directory rule is coarser than that: it holds a temporary
 * directory and a database together by the file that holds them, not by the
 * code that connects them. A file that creates a directory for something else
 * and opens a database of its own is reported too — the rule cannot tell the
 * two apart, and says so here rather than in a fix it cannot make.
 *
 * ## Why the rule follows the seam
 *
 * The rule is about the **seam** a file opens a database through, not about one
 * spelling of it. `AppDatabaseFactory.build(…)` is the production seam, but a
 * file that reaches it through another name — `import …AppDatabaseFactory as
 * Factory`, or `val factory = AppDatabaseFactory` — opens the same database
 * through a name the rule has never heard of. So the rule asks three questions
 * of every file:
 *
 * 1. **Does the file call an opening it bound?** An import of a member of the
 *    factory that opens, of a function that opens, or of Room's builder binds
 *    the seam — but a bound seam the file never calls opens nothing, so the
 *    import counts only where the call is, under the name the import bound.
 * 2. **Does the file name the factory?** Any mention of the factory under any
 *    name it is bound to is an opening — including under a local variable that
 *    holds it. Two kinds of mention open nothing: a local that holds the
 *    factory **only** to read the migration list, which is the factory's one
 *    member that opens no database, so that file is a reader and not an owner;
 *    and a local that holds the factory and never uses it, because a mention is
 *    not a call.
 * 3. **Does the file call the seam?** A file in the package that declares the
 *    seam functions calls them without an import at all, and a wildcard import
 *    binds the factory's members under no name of its own — so the call, not
 *    the import, is what tells the rule that a database is opened.
 *
 * The one legitimate exception is that list: `AppDatabaseFactory.manualMigrations`
 * is a read of a list, not an opening of a database, and the rule must not
 * report it — under any spelling, including through an alias.
 */
@Tag("fast")
class DatabaseTestFixtureHasOneOwnerTest {
    /** The source set this module's JVM test run executes; the other one is `commonTest`. */
    private val jvmTestSet = "jvmTest"

    /** The source set that compiles into the JVM test run rather than into a platform test. */
    private val commonTestSet = "commonTest"

    /** The one file allowed to open a database and to own a temporary directory. */
    private val ownerPath = "$jvmTestSet/core/database/DatabaseTestFixture.kt"

    /** This file: it names what it forbids, so it cannot be held to it. */
    private val guardPath = "$jvmTestSet/arch/DatabaseTestFixtureHasOneOwnerTest.kt"

    @Test
    fun `there is exactly one DatabaseTestFixture, at the owner path`() {
        val copies =
            testSources
                .filter { it.file.name == "DatabaseTestFixture.kt" }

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
        val copyUnderCommonTest = "$commonTestSet/arch/DatabaseTestFixtureHasOneOwnerTest.kt"

        assertTrue(
            !isExempt(copyUnderCommonTest, guardPath),
            "a copy of the guard under $commonTestSet is exempt from the rule it guards",
        )
        assertTrue(
            !isExempt("$commonTestSet/core/database/DatabaseTestFixture.kt", ownerPath),
            "a copy of the fixture under $commonTestSet owns the database twice",
        )
        assertTrue(
            isExempt(guardPath, guardPath),
            "the guard is not exempt from its own rule",
        )
    }

    @Test
    fun `no test file opens a database outside the fixture`() {
        val offenders =
            exemptableSources()
                .filter { source -> FixtureRule.opensADatabase(source.source) }
                .map { it.file.name }

        assertTrue(
            offenders.isEmpty(),
            "These files open a database themselves. Every test database comes from " +
                "DatabaseTestFixture — the fixture decides whether the database is in " +
                "memory or on disk, owns the temporary directory and closes what it " +
                "opened: $offenders",
        )
    }

    @Test
    fun `the matcher does not report an opening that is only referred to`() {
        // The other half of the positive control: an import binds the seam, but
        // only a call opens a database - and a reference to a function is not a
        // call. A file that only refers to an opening opens nothing, and a gate
        // that reports it is a gate nobody keeps.
        val uncalled = SeamControls.uncalled

        uncalled.forEach { (what, source) ->
            assertTrue(
                !FixtureRule.opensADatabase(source),
                "$what is imported but never called — it opens no database, and the matcher reports it anyway",
            )
        }
    }

    @Test
    fun `no test file manages a temporary database directory outside the fixture`() {
        val offenders =
            exemptableSources()
                .filter { source -> FixtureRule.managesADatabaseDirectory(source.source) }
                .map { it.file.name }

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
            testSources.firstOrNull { it.isTheOwner() }
                ?: error("$ownerPath is missing — the tests have no owner")

        assertTrue(
            FixtureRule.opensADatabase(fixture.source),
            "no opening matcher matched the fixture — the rule cannot fail",
        )
        assertTrue(
            FixtureRule.managesADatabaseDirectory(fixture.source),
            "the temporary-directory rule cannot match the fixture — it cannot fail there either",
        )
    }

    @Test
    fun `the matcher sees the opening under every spelling of the seam`() {
        // The positive control for the matcher itself. A matcher that knew only
        // `AppDatabaseFactory.build(` would be bypassed by an aliased import, by a
        // local name, or by the factory used as a receiver.
        val openings = SeamControls.seamOpenings

        openings.forEach { (what, source) ->
            assertOpens(what, source)
        }
    }

    @Test
    fun `the matcher sees the opening through a callable reference`() {
        // The third spelling: a file that binds the seam as a callable reference
        // and then invokes it opens a database - it just says so in two steps.
        val openings = SeamControls.callableReferenceOpenings

        openings.forEach { (what, source) ->
            assertOpens(what, source)
        }
    }

    @Test
    fun `the matcher sees the opening under every spelling of Room's builder`() {
        // The same positive control for the other seam: Room's builders open a
        // database too, and a matcher that knew only the factory would miss a
        // file that opens one through Room.
        val openings = SeamControls.roomBuilderOpenings

        openings.forEach { (what, source) ->
            assertOpens(what, source)
        }
    }

    @Test
    fun `the temporary-directory rule needs a directory and a database`() {
        // The rule reports a file that manages a temporary directory AND refers to
        // a database. Either half alone is a file the rule has no business in, so
        // the halves need controls of their own.
        val onlyTheDirectory =
            """
            import kotlin.io.createTempDirectory

            fun directory() = createTempDirectory("scratch")
            """.trimIndent()
        val onlyTheDatabase =
            """
            import com.singularity.todo.core.database.AppDatabaseFactory

            fun open(path: String) = AppDatabaseFactory.build(path)
            """.trimIndent()
        val both =
            """
            import kotlin.io.createTempDirectory
            import com.singularity.todo.core.database.AppDatabaseFactory

            fun open(path: String) = createTempDirectory("database").let { AppDatabaseFactory.build(path) }
            """.trimIndent()
        val seam =
            """
            import kotlin.io.createTempDirectory
            import com.singularity.todo.core.database.buildInMemoryAppDatabase

            fun open(path: String) = createTempDirectory("database").let { buildInMemoryAppDatabase(path) }
            """.trimIndent()
        val builder =
            """
            import kotlin.io.createTempDirectory
            import androidx.room3.Room

            fun open(path: String) =
                createTempDirectory("database").let { Room.inMemoryDatabaseBuilder<AppDatabase>(it).build() }
            """.trimIndent()

        assertFalse(
            FixtureRule.managesADatabaseDirectory(onlyTheDirectory),
            "a temporary directory that holds no database is none of the fixture's business",
        )
        assertFalse(
            FixtureRule.managesADatabaseDirectory(onlyTheDatabase),
            "a database that lives in no temporary directory is none of the fixture's business",
        )
        listOf(
            "the factory" to both,
            "a seam that opens" to seam,
            "a builder of Room" to builder,
        ).forEach { (what, source) ->
            assertTrue(
                FixtureRule.managesADatabaseDirectory(source),
                "a temporary directory that holds a database through $what is the fixture's business — " +
                    "the rule cannot fail there",
            )
        }
    }

    @Test
    fun `the temporary-directory rule wants a call, not a reference`() {
        // The same rule the opening matcher follows: a reference to the function
        // that nobody invokes creates no directory, and a file that holds one is
        // not a file that manages a temporary directory.
        val uncalled =
            """
            import kotlin.io.createTempDirectory
            import com.singularity.todo.core.database.AppDatabaseFactory

            val directoryFactory = ::createTempDirectory

            fun open(path: String) = AppDatabaseFactory.build(path)
            """.trimIndent()

        assertFalse(
            FixtureRule.managesADatabaseDirectory(uncalled),
            "a reference to the directory function that nobody calls creates no directory — " +
                "the rule reports a file that manages nothing",
        )
    }

    @Test
    fun `the temporary-directory rule follows an escaped alias`() {
        // A backtick escapes an identifier; it does not change the name it binds.
        // The alias of the directory function is the alias, whatever escapes it.
        val escaped =
            """
            import kotlin.io.createTempDirectory as `tempDir`
            import com.singularity.todo.core.database.AppDatabaseFactory

            fun open(path: String) = tempDir("database").let { AppDatabaseFactory.build(path) }
            """.trimIndent()
        val nested =
            """
            import kotlin.io.createTempDirectory
            import com.singularity.todo.core.database.AppDatabaseFactory

            fun unrelated() {
                fun createTempDirectory() = File("scratch")
            }

            fun open(path: String) = createTempDirectory("database").let { AppDatabaseFactory.build(path) }
            """.trimIndent()
        val member =
            """
            import kotlin.io.createTempDirectory
            import com.singularity.todo.core.database.AppDatabaseFactory

            class Helper {
                fun createTempDirectory() = File("scratch")
            }

            fun open(path: String) = createTempDirectory("database").let { AppDatabaseFactory.build(path) }
            """.trimIndent()

        listOf(
            "an escaped alias" to escaped,
            "a helper of the same name in another function" to nested,
            "a member of the same name in another class" to member,
        ).forEach { (what, source) ->
            assertTrue(
                FixtureRule.managesADatabaseDirectory(source),
                "$what is a temporary directory that holds a database — the rule cannot fail there",
            )
        }
    }

    @Test
    fun `the temporary-directory rule wants the library's function, not a local helper`() {
        // A file that declares a helper of the same name shadows the function of
        // the standard library: the call in it is a call of the helper, and a
        // helper that creates no temporary directory manages none. The call that
        // names the library outright is the library's call all the same.
        val helper =
            """
            import com.singularity.todo.core.database.AppDatabaseFactory

            private fun createTempDirectory(): File = File("scratch")

            fun open(path: String) {
                createTempDirectory()
                AppDatabaseFactory.build(path)
            }
            """.trimIndent()
        val named =
            """
            import com.singularity.todo.core.database.AppDatabaseFactory
            import java.nio.file.Files

            private fun createTempDirectory(): File = File("scratch")

            fun open(path: String) {
                createTempDirectory()
                Files.createTempDirectory("database").let { AppDatabaseFactory.build(path) }
            }
            """.trimIndent()

        assertFalse(
            FixtureRule.managesADatabaseDirectory(helper),
            "a helper of the same name manages no temporary directory — " +
                "the rule reports a file that manages nothing",
        )
        val member =
            """
            import com.singularity.todo.core.database.AppDatabaseFactory

            class Helper {
                fun createTempDirectory() = File("scratch")

                fun open(path: String) {
                    createTempDirectory()
                    AppDatabaseFactory.build(path)
                }
            }
            """.trimIndent()

        assertFalse(
            FixtureRule.managesADatabaseDirectory(member),
            "a member of the same name manages no temporary directory — " +
                "the rule reports a file that manages nothing",
        )
        assertTrue(
            FixtureRule.managesADatabaseDirectory(named),
            "a call that names the library is the library's call — the rule cannot fail there",
        )
    }

    @Test
    fun `the matcher sees a temporary directory through a callable reference`() {
        // The same shape the opening matcher follows: a reference the file calls
        // creates a directory, wherever it is held.
        val held =
            """
            import kotlin.io.createTempDirectory
            import com.singularity.todo.core.database.AppDatabaseFactory

            val makeDirectory = ::createTempDirectory

            fun open(path: String) =
                makeDirectory("database").let {
                    AppDatabaseFactory.build(path)
                }
            """.trimIndent()
        val aliased =
            """
            import kotlin.io.createTempDirectory as tempDir
            import com.singularity.todo.core.database.AppDatabaseFactory

            val makeDirectory = ::tempDir

            fun open(path: String) =
                makeDirectory("database").let {
                    AppDatabaseFactory.build(path)
                }
            """.trimIndent()
        val invokedWhereItStands =
            """
            import kotlin.io.createTempDirectory
            import com.singularity.todo.core.database.AppDatabaseFactory

            fun open(path: String) =
                ::createTempDirectory.invoke("database").let {
                    AppDatabaseFactory.build(path)
                }
            """.trimIndent()
        val invokedInsideALambda =
            """
            import kotlin.io.createTempDirectory
            import com.singularity.todo.core.database.AppDatabaseFactory

            val makeDirectory = ::createTempDirectory

            fun open(path: String) =
                makeDirectory.let { it("database") }.let {
                    AppDatabaseFactory.build(path)
                }
            """.trimIndent()

        listOf(
            "a reference held in a local" to held,
            "an aliased reference" to aliased,
            "a reference invoked where it stands" to invokedWhereItStands,
            "a reference invoked inside a lambda" to invokedInsideALambda,
        ).forEach { (what, source) ->
            assertTrue(
                FixtureRule.managesADatabaseDirectory(source),
                "$what creates a temporary directory that holds a database — the rule cannot fail there",
            )
        }
    }

    @Test
    fun `the matcher sees a temporary directory under every name of the work`() {
        // The rule knows three operations, and each of them manages a directory:
        // the one that holds a file, the one that removes a tree, and the one that
        // creates a directory. Each shape needs a control of its own - a matcher
        // that lost one of the names would keep the other controls green.
        val file =
            """
            import kotlin.io.createTempFile
            import com.singularity.todo.core.database.AppDatabaseFactory

            fun open(path: String) = createTempFile("database", ".db").let {
                AppDatabaseFactory.build(path)
            }
            """.trimIndent()
        val removed =
            """
            import kotlin.io.deleteRecursively
            import com.singularity.todo.core.database.AppDatabaseFactory

            fun open(path: String, directory: File) = directory.deleteRecursively().let {
                AppDatabaseFactory.build(path)
            }
            """.trimIndent()

        val handedToACall =
            """
            import kotlin.io.createTempDirectory
            import com.singularity.todo.core.database.AppDatabaseFactory

            private fun open(directory: () -> File) = directory()

            fun open2() = open(::createTempDirectory).let {
                AppDatabaseFactory.build("path")
            }
            """.trimIndent()

        listOf(
            "a temporary file" to file,
            "a removed directory tree" to removed,
            "a directory function handed to a call" to handedToACall,
        ).forEach { (what, source) ->
            assertTrue(
                FixtureRule.managesADatabaseDirectory(source),
                "$what is a temporary directory that holds a database — the rule cannot fail there",
            )
        }
    }

    @Test
    fun `the temporary-directory rule reads code, not text`() {
        // A name in a string is text: a message that mentions the function opens
        // no directory, the same way a seam named in a string opens no database.
        val text =
            """
            import com.singularity.todo.core.database.AppDatabaseFactory

            fun open(path: String) {
                val message = "createTempDirectory("
                return AppDatabaseFactory.build(path)
            }
            """.trimIndent()

        assertFalse(
            FixtureRule.managesADatabaseDirectory(text),
            "a name inside a string opens no directory — the rule reports a file that manages nothing",
        )
    }

    @Test
    fun `the matcher sees a temporary directory under an alias`() {
        // A file that binds the function under an alias calls it by the alias:
        // the name the rule knows is not in the file, so the rule has to follow
        // the binding, the way the opening matcher follows the seams it guards.
        val aliased =
            """
            import kotlin.io.createTempDirectory as tempDir
            import com.singularity.todo.core.database.AppDatabaseFactory

            fun open(path: String) = tempDir("database").let { AppDatabaseFactory.build(path) }
            """.trimIndent()

        assertTrue(
            FixtureRule.managesADatabaseDirectory(aliased),
            "a temporary directory created under an alias is not seen — the rule cannot fail there",
        )
    }

    @Test
    fun `the scan reads both source sets and finds a planted offender`() {
        // The scan is the other half of the rule. A root that points nowhere leaves
        // the gate green over an empty tree, and a scan that stops reading files
        // leaves it green over the whole tree — so the scan itself needs a control.
        val bySet = testSources.map { it.location.substringBefore('/') }.toSet()

        assertTrue(bySet.contains(jvmTestSet), "the scan read no $jvmTestSet file — its root moved")
        assertTrue(bySet.contains(commonTestSet), "the scan read no $commonTestSet file — its root moved")

        val planted = Files.createTempDirectory("arch-gate-scan").toFile()
        try {
            val offender = File(planted, "com/singularity/todo/arch/Offender.kt")
            offender.parentFile.mkdirs()
            offender.writeText(
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(path: String) = AppDatabaseFactory.build(path)
                """.trimIndent(),
            )

            val scanned = scanSourceSets(listOf(jvmTestSet to planted))

            assertTrue(scanned.isNotEmpty(), "the scan walked a root with a file in it and found nothing")
            assertTrue(
                scanned.any { FixtureRule.opensADatabase(it.source) },
                "the scan found the planted file but does not read it as an opening",
            )
        } finally {
            planted.deleteRecursively()
        }
    }

    /** The claim every positive control makes: this spelling opens a database. */
    private fun assertOpens(
        what: String,
        source: String,
    ) {
        assertTrue(
            FixtureRule.opensADatabase(source),
            "$what opens a database — the matcher does not see it",
        )
    }

    @Test
    fun `the matcher does not report a file that opens no database`() {
        // The other half of the positive control: a matcher that named the factory
        // without an exception would report the read of the migration list, and a
        // gate that reports a legitimate file is a gate nobody keeps.
        val reads = SeamControls.migrationReads

        reads.forEach { (what, source) ->
            assertTrue(
                !FixtureRule.opensADatabase(source),
                "$what opens no database — the matcher reports it anyway",
            )
        }
    }

    /** One file of the test tree: the file, where it sits, and its source. */
    private data class TestFile(val file: File, val location: String, val source: String)

    /** Every Kotlin file of this module's JVM test run: `jvmTest` and `commonTest`. */
    private val testSources: List<TestFile> by lazy {
        scanSourceSets(
            listOf(jvmTestSet to SourceScan.jvmTestSourcesRoot(), commonTestSet to SourceScan.commonTestSourcesRoot()),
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
                    TestFile(file, "$sourceSet/${file.pathInPackage()}", KotlinText.stripComments(file.readText()))
                }
        }

    private fun exemptableSources(): List<TestFile> = testSources.filterNot { it.isTheOwner() || it.isTheGuard() }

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

/**
 * The rule the guard applies: which files open a database, and which manage a
 * temporary directory that holds one.
 *
 * The matcher lives outside the guard class on purpose: the class is the gate -
 * what is scanned, what is exempt and what the controls are - and this is the
 * matcher the gate drives.
 */
private object FixtureRule {
    /** The factory that opens a database. */
    private const val FACTORY_NAME = "AppDatabaseFactory"

    /** The one member of the factory that opens no database: the list it registers. */
    private const val READ_ONLY_MEMBER = "manualMigrations"

    /**
     * The functions that open a database wherever they are called, and the package
     * each of them is declared in.
     *
     * The package matters: a call of one of these names in a file that neither
     * declares the package nor imports the function is a call of something else
     * that happens to have the same name.
     */
    private val openingFunctions =
        mapOf(
            "buildInMemoryAppDatabase" to "com.singularity.todo.core.database",
            "createSqlDriver" to "com.singularity.todo.core.database.contract",
        )

    /** Room's builders by name: an import of one of them binds the builder it is. */
    private val roomBuilderFunctions = listOf("databaseBuilder", "inMemoryDatabaseBuilder")

    /** The class the builders belong to: a call through it is a call of Room’s. */
    private const val ROOM_CLASS = "Room"

    /** The package Room lives in: a wildcard of it binds every builder. */
    private const val ROOM_PACKAGE = "androidx.room3"

    /** The path of Room itself: a call through it needs no import. */
    private const val ROOM_CLASS_PATH = "androidx.room3.Room"

    /**
     * The member of the factory that opens a database, called unqualified.
     *
     * A wildcard import of the factory brings every member in without a name:
     * the read of the migration list and the opening alike. The call tells them
     * apart.
     */
    private const val FACTORY_MEMBER_NAME = "build"

    /**
     * An import line: the path it names and the name the file calls it by.
     *
     * The alias may be escaped: a backtick escapes an identifier without changing
     * the name it binds, so the alias is the name either way.
     */
    private val importStatement =
        Regex("""(?m)^\s*import\s+([\w.]+(?:\.\*)?)(?:\s+as\s+(`?\w+`?))?\s*$""")

    /** One import: the path it names and the name the file calls it by. */
    private data class Import(val path: String, val localName: String) {
        /** Whether the import brings in every member of what it names. */
        val isWildcard: Boolean get() = path.endsWith(".*")

        /** The path the import names, without the wildcard marker. */
        val target: String get() = if (isWildcard) path.dropLast(2) else path

        /** The member of the package the import names. */
        val member: String get() = target.substringAfterLast('.')
    }

    /**
     * Whether the import binds a builder of Room.
     *
     * The builder has to come from Room: an import of a helper of the same name
     * from another package binds a different function under that name.
     */
    private fun Import.bindsRoomBuilder(): Boolean =
        member in roomBuilderFunctions && target.startsWith("$ROOM_PACKAGE.")

    /** What manages a temporary directory: a call of one of these names. */
    private val temporaryDirectoryWork =
        Regex("""\b(createTempDirectory|createTempFile|deleteRecursively)\s*\(""")

    /** The members whose call manages a temporary directory. */
    private val temporaryDirectoryFunctions =
        setOf("createTempDirectory", "createTempFile", "deleteRecursively")

    /**
     * Whether the source manages a temporary directory that holds a database.
     *
     * Both halves are needed: a temporary directory is none of the fixture's
     * business on its own, and a database that lives in memory is none of it
     * either. The fixture owns the directory that holds a database.
     *
     * The two halves are held together by the file, not by the code: the rule
     * reports a file that manages a temporary directory and refers to a database,
     * and it cannot tell whether the one is the directory of the other.
     */
    fun managesADatabaseDirectory(source: String): Boolean {
        // A name in a string is text, not code: `createTempDirectory(` inside a
        // message opens no directory. The same rule the opening matcher follows
        // for the seams it guards.
        // A backtick escapes an identifier; it does not change the name it
        // binds, so an escaped alias is the same alias.
        val code = KotlinText.stripCode(source).replace("`", "")
        return managesTemporaryDirectory(code) && databaseReference.containsMatchIn(code)
    }

    /**
     * Whether the source manages a temporary directory, under any spelling.
     *
     * A call is what [temporaryDirectoryWork] matches — a reference that nobody
     * invokes creates no directory, the same way an uncalled seam opens no
     * database. A reference the file does invoke is a call, wherever it is held.
     * A file that binds one of the names under an alias calls it by the alias, so
     * the alias is matched too — the same rule the opening matcher follows for the
     * seams it guards. A name the file declares itself is not the function of the
     * standard library: the declaration shadows it, and a helper of its own name
     * manages no temporary directory.
     */
    private fun managesTemporaryDirectory(source: String): Boolean {
        // The imports are not the work: an import of the function says nothing
        // about whether the file calls it, so the code is what is read.
        val code = withoutLocalDirectoryNames(source.replace(importStatement, ""))
        // A call, not a mention: a reference to the function that nobody invokes
        // creates no directory, the same way an uncalled seam opens no database.
        if (callsMatching(code, temporaryDirectoryWork)) return true

        // A reference the file calls is a call, wherever it is held: the same
        // rule the opening matcher follows for the seams it guards.
        if (temporaryDirectoryFunctions.any { name -> callsTheReference(Regex.escape(name), code) }) return true

        val aliases =
            importsOf(source)
                .filter { it.member in temporaryDirectoryFunctions && it.localName != it.member }
                .map { it.localName }

        return aliases.any { alias -> callsThe(alias, code) }
    }

    /**
     * The code with the calls of the directory functions the file declares removed.
     *
     * A declaration shadows the function of the standard library where it stands:
     * a top-level `createTempDirectory` shadows it in the whole file, a member of
     * a class shadows it in the class, and a helper inside a function shadows it
     * in that function. The call in the scope of the declaration is a call of the
     * helper, and a helper that creates no temporary directory manages none. The
     * call that names the library outright — `Files.createTempDirectory(` — stays
     * a call of the library.
     */
    private fun withoutLocalDirectoryNames(code: String): String {
        val shadows = shadowedDirectoryNames(code)
        if (shadows.isEmpty()) return code

        val calls =
            shadows.flatMap { (name, scope) ->
                val escaped = Regex.escape(name)
                val call = Regex("""(?<![\w.])::\s*$escaped\b|(?<![\w.])$escaped\s*\(""")
                call
                    .findAll(code)
                    .filter { it.range.first in scope }
                    .map { it.range }
                    .toList()
            }
        if (calls.isEmpty()) return code

        // The calls are blanked, not removed: the text keeps its length, so the
        // places the other rules read still point at the same characters.
        val text = code.toCharArray()
        for (range in calls) {
            for (index in range) text[index] = ' '
        }
        return String(text)
    }

    /**
     * The directory functions the file declares, each with the scope it shadows.
     *
     * The scope of a declaration is the block it stands in: the whole file for a
     * top-level declaration, and the block that holds it for any other.
     */
    private fun shadowedDirectoryNames(code: String): List<Pair<String, IntRange>> =
        Regex("""\bfun\b[^\n(=]*?\b(\w+)\s*\(""")
            .findAll(code)
            .mapNotNull { match ->
                val name = match.groupValues[1]
                if (name !in temporaryDirectoryFunctions) return@mapNotNull null
                val depth = bracesBefore(code, match.range.first)
                val scope = blockStart(code, match.range.first, depth)..endOfBlock(code, match.range.first, depth)
                name to scope
            }.toList()

    /**
     * The place where the block that holds the given place begins.
     *
     * The block is the one the place stands in: the body of a class, of an object
     * or of a function. A top-level declaration stands in no block at all.
     */
    private fun blockStart(
        code: String,
        at: Int,
        depth: Int,
    ): Int {
        if (depth == 0) return 0
        var level = 0
        var index = at - 1
        while (index >= 0) {
            when (code[index]) {
                '}' -> {
                    level++
                }

                '{' -> {
                    if (level == 0) return index
                    level--
                }
            }
            index--
        }
        return 0
    }

    private fun bracesBefore(
        code: String,
        at: Int,
    ): Int {
        val front = code.substring(0, at)
        return front.count { it == '{' } - front.count { it == '}' }
    }

    /**
     * The place where the block that holds the given place ends.
     *
     * A top-level declaration holds the whole file; any other holds the block it
     * stands in, and the block ends where its braces balance again.
     */
    private fun endOfBlock(
        code: String,
        at: Int,
        depth: Int,
    ): Int {
        if (depth == 0) return code.length - 1
        var open = depth
        var index = at
        while (index < code.length) {
            when (code[index]) {
                '{' -> {
                    open++
                }

                '}' -> {
                    open--
                    if (open < depth) return index - 1
                }
            }
            index++
        }
        return code.length - 1
    }

    /**
     * The names that make a temporary directory a database directory.
     *
     * They are the names the opening matcher knows: a seam that opens, a builder
     * of Room, the factory and the fixture itself. The two halves of the rule then
     * agree on what a database is.
     */
    private val databaseNames =
        (
            openingFunctions.keys +
                roomBuilderFunctions +
                listOf(FACTORY_NAME, "DatabaseTestFixture", "AppDatabase")
        ).distinct().joinToString("|") { Regex.escape(it) }

    /** What makes a temporary directory a database directory, whatever it is named. */
    private val databaseReference = Regex("""\b($databaseNames)\b""")

    /** The package the file declares, or an empty string when it declares none. */
    private fun packageOf(source: String): String =
        Regex("""(?m)^\s*package\s+([\w.]+)""")
            .find(source)
            ?.groupValues
            ?.get(1)
            ?: ""

    /** The imports of the file: the path each names, and the name the file calls it. */
    private fun importsOf(source: String): List<Import> =
        importStatement
            .findAll(source)
            .map { match ->
                val path = match.groupValues[1]
                val localName = match.groupValues[2].trim('`')
                Import(path, localName.ifEmpty { path.trimEnd('*').trimEnd('.').substringAfterLast('.') })
            }.toList()

    /**
     * Whether the source opens a database.
     *
     * Two questions, both answered from the file itself:
     *
     * 1. Does it call an opening it bound — an import of a member of the factory that
     *    opens, of a function that opens, or of Room's builder? The import is the
     *    binding; the call may come under any name, and an import that is never
     *    called opens nothing, so it is not an opening.
     * 2. Does it name the factory under any name it is bound to? The factory's only
     *    member that opens no database is the migration list, so a mention that is not
     *    that list is an opening — through an alias, through a local name, or as a
     *    receiver. A local that holds the factory only to read the list is a reader.
     */
    fun opensADatabase(source: String): Boolean {
        // A backtick escapes an identifier; it does not change the name it
        // binds, so an escaped call is the same call.
        val code = KotlinText.stripCode(source).replace("`", "")
        val imports = importsOf(code)
        val body = code.replace(importStatement, "")

        val bindsAnOpening =
            imports.any { import ->
                when {
                    import.isWildcard -> bindsAnOpeningThrough(import, body)
                    import.member == READ_ONLY_MEMBER -> false
                    import.member == FACTORY_NAME -> false
                    import.path.contains(".$FACTORY_NAME.") -> callsTheBinding(import, body)
                    import.member in openingFunctions -> callsTheSeamBinding(import, body)
                    import.bindsRoomBuilder() -> callsTheBinding(import, body)
                    else -> false
                }
            }

        val factoryNames =
            buildSet {
                add(FACTORY_NAME)
                imports
                    .filter { it.member == FACTORY_NAME && !it.isWildcard }
                    .forEach { add(it.localName) }
            }
        val withoutTheRead = withoutTheMigrationRead(body, factoryNames)
        // The reference comes first: a holder that only ever held a reference nobody
        // calls is not a holder the rule has to report.
        val withoutTheReference = withoutTheUnusedReference(withoutTheRead, factoryNames)
        val withoutTheHolder = withoutTheUnusedFactoryHolder(withoutTheReference, factoryNames)
        val namesTheFactory =
            factoryNames.any { name ->
                Regex("""\b${Regex.escape(name)}\b""").containsMatchIn(withoutTheHolder)
            }

        val callsTheSeam = callsTheSeam(body, imports, packageOf(code))

        return bindsAnOpening || namesTheFactory || callsRoomBuilder(body, imports) || callsTheSeam
    }

    /**
     * Whether the body calls a seam function that opens a database.
     *
     * The call may come under the name of the function, or through a local that
     * holds a callable reference to it — a file in the package that declares the
     * seam calls it without an import, so the call has to be found without one.
     */
    private fun callsTheSeam(
        body: String,
        imports: List<Import>,
        packageName: String,
    ): Boolean =
        openingFunctions.any { (name, declaringPackage) ->
            val bound =
                imports.any { it.member == name && it.target.startsWith("$declaringPackage.") } ||
                    imports.any { it.isWildcard && it.target == declaringPackage }
            val samePackage = packageName == declaringPackage
            ((bound || samePackage) && callsThe(name, body)) ||
                callsTheQualified(declaringPackage, listOf(name), body)
        }

    /**
     * Whether the body calls the seam an import bound.
     *
     * The import binds the name only when it comes from the package that
     * declares the seam: an import of a same-named helper of another package
     * binds a different function under the same name.
     */
    private fun callsTheSeamBinding(
        import: Import,
        body: String,
    ): Boolean {
        val declaring = openingFunctions[import.member].orEmpty()
        return import.target.startsWith("$declaring.") && callsTheBinding(import, body)
    }

    /**
     * Whether the body opens a database through Room's builders.
     *
     * The call may come through a receiver (`R.databaseBuilder(…)»), under the
     * builder's own name, or through a local that holds a callable reference to
     * it — `val opener = Room::databaseBuilder».
     */
    private fun callsRoomBuilder(
        body: String,
        imports: List<Import>,
    ): Boolean {
        // A builder the file imported by name from Room, or a wildcard that bound
        // them all. An import of a helper of the same name from another package
        // binds a different function under that name.
        val bound =
            imports.any { it.bindsRoomBuilder() } ||
                imports.any { it.isWildcard && it.target in setOf(ROOM_PACKAGE, ROOM_CLASS_PATH) }
        if (bound && roomBuilderFunctions.any { builder -> callsThe(builder, body) }) return true

        // A builder called through the fully qualified path of Room: it needs
        // no import and no receiver to name Room's own builder.
        if (callsTheQualified(ROOM_CLASS_PATH, roomBuilderFunctions, body)) return true

        // A builder called through the receiver it was bound to: `Room.databaseBuilder(…)`
        // or the alias the file imported it under. The receiver is what tells Room's
        // builder from a helper of the same name.
        val receivers =
            imports
                .filter { it.member == ROOM_CLASS && !it.isWildcard }
                .map { it.localName }
        return receivers.any { receiver -> callsThrough(receiver, body) }
    }

    /**
     * Whether the body calls a builder of Room through the given receiver.
     *
     * The call may come under the receiver (`Room.databaseBuilder(…)`) or through
     * a local that holds a callable reference to it — `val opener = Room::databaseBuilder`.
     */
    private fun callsThrough(
        receiver: String,
        body: String,
    ): Boolean {
        val names = roomBuilderFunctions.joinToString("|") { Regex.escape(it) }
        val direct = Regex("""\b${Regex.escape(receiver)}\s*\.\s*(?:$names)\s*(?:<[^<>\n]*>)?\s*\(""")
        if (callsMatching(body, direct)) return true

        val reference =
            Regex("""\b(?:val|var)\s+(\w+)\s*(?::[^=\n]+)?=\s*${Regex.escape(receiver)}\s*::\s*(?:$names)\b""")
        val heldAndCalled =
            reference.findAll(body).any { match ->
                val local = match.groupValues[1]
                callsName(Regex.escape(local), body) || invokesInsideLambda(Regex.escape(local), body)
            }
        val invokedWhereItStands =
            callsMatching(body, Regex("""\b${Regex.escape(receiver)}\s*::\s*(?:$names)\b\s*(?:\.\s*invoke\s*)?\("""))
        // A reference handed to a call in the same expression - `open(Room::databaseBuilder)` -
        // is an opening the gate cannot follow: the consumer receives the builder.
        val handedToACall =
            callsMatching(body, Regex("""[(,]\s*(?:\w+\s*)?${Regex.escape(receiver)}\s*::\s*(?:$names)\b"""))
        return heldAndCalled || invokedWhereItStands || handedToACall
    }

    /**
     * Whether the body calls one of the names through its package.
     *
     * A fully qualified call needs no import and no receiver: it names the
     * owner of the function outright, so it is the seam or the builder itself.
     */
    private fun callsTheQualified(
        qualifier: String,
        names: List<String>,
        body: String,
    ): Boolean {
        val alternatives = names.joinToString("|") { Regex.escape(it) }
        val called =
            callsMatching(
                body,
                Regex("""\b${Regex.escape(qualifier)}\s*\.\s*(?:$alternatives)\s*(?:<[^<>\n]*>)?\s*\("""),
            )
        if (called) return true

        // The same name held as a callable reference: `val opener = pkg.Owner::name`.
        val reference =
            Regex(
                """\b(?:val|var)\s+(\w+)\s*(?::[^=\n]+)?=\s*${Regex.escape(
                    qualifier,
                )}\s*(?:\.|::)\s*(?:$alternatives)\b""",
            )
        val heldAndCalled =
            reference.findAll(body).any { match -> callsName(Regex.escape(match.groupValues[1]), body) }
        val invokedWhereItStands =
            callsMatching(
                body,
                Regex("""\b${Regex.escape(qualifier)}\s*::\s*(?:$alternatives)\b\s*(?:\.\s*invoke\s*)?\("""),
            )
        // A reference handed to a call in the same expression -
        // `open(androidx.room3.Room::databaseBuilder)` - is an opening the gate cannot
        // follow: the consumer receives the builder.
        val handedToACall =
            callsMatching(
                body,
                Regex("""[(,]\s*(?:\w+\s*)?${Regex.escape(qualifier)}\s*::\s*(?:$alternatives)\b"""),
            )
        return heldAndCalled || invokedWhereItStands || handedToACall
    }

    /**
     * Whether a wildcard import binds an opening.
     *
     * A wildcard import names no member, so the import itself says nothing; the
     * call does. A wildcard of the factory brings in the member that opens and
     * the member that only reads - the call tells them apart. A wildcard of a
     * package brings in the seam functions of that package under their own
     * names, which the call to them names.
     */
    private fun bindsAnOpeningThrough(
        import: Import,
        body: String,
    ): Boolean =
        when {
            import.member == FACTORY_NAME -> callsThe(FACTORY_MEMBER_NAME, body)
            else -> false
        }

    /**
     * Whether the file calls what an import bound.
     *
     * An import of an opening is a binding, not an opening: a file that imports
     * the factory's builder and never calls it opens no database, and a gate
     * that reports such a file is a gate nobody keeps. The call may come under
     * the name the import bound — the alias, or the member it names.
     */
    private fun callsTheBinding(
        import: Import,
        body: String,
    ): Boolean = callsThe(import.localName, body)

    /**
     * Whether the body calls the given name.
     *
     * The call may come under the name itself, or through a local variable that
     * holds a callable reference to it: the file opens the database, it just
     * says so in two steps. A reference that is never called opens nothing.
     */
    private fun callsThe(
        name: String,
        body: String,
    ): Boolean {
        val escaped = Regex.escape(name)
        if (callsName(escaped, body)) {
            return true
        }
        return callsTheReference(escaped, body)
    }

    /**
     * Whether the body invokes the local inside a lambda it hands it to.
     *
     * `opener.let { it(path) }` calls the reference, but the call sits behind the
     * parameter of the lambda. A reference that is only passed on —
     * `inspect(opener)` — is handed over, not called, and opens nothing: the rule
     * asks for an invocation, not for a second mention.
     */
    private fun invokesInsideLambda(
        escaped: String,
        body: String,
    ): Boolean =
        Regex("""\b$escaped\s*\.\s*(?:let|also|apply)\s*\{""")
            .findAll(body)
            .any { match ->
                val block = blockOf(body, match.range.last)
                val parameter = Regex("""\s*(\w+)\s*->""").find(block)?.groupValues?.get(1) ?: "it"
                Regex("""\b${Regex.escape(parameter)}\s*(?:\(|\?*\.\s*invoke\s*\()""").containsMatchIn(block)
            }

    /** The text of the block that starts at the given brace. */
    private fun blockOf(
        body: String,
        at: Int,
    ): String {
        var depth = 0
        var index = at
        while (index < body.length) {
            when (body[index]) {
                '{' -> {
                    depth++
                }

                '}' -> {
                    depth--
                    if (depth == 0) return body.substring(at + 1, index)
                }
            }
            index++
        }
        return body.substring(at + 1)
    }

    /**
     * Whether the body calls what a reference to the given name points at.
     *
     * The reference may sit in a local and be called there, or be invoked where
     * it stands — `opener(path)` and `::createSqlDriver.invoke()` are the same
     * call, and both open the database.
     */
    private fun callsTheReference(
        escaped: String,
        body: String,
    ): Boolean {
        val reference = Regex("""\b(?:val|var)\s+(\w+)\s*(?::[^=\n]+)?=\s*(?:\w+\s*)?::\s*$escaped\b""")
        val heldAndCalled =
            reference.findAll(body).any { match ->
                val local = match.groupValues[1]
                callsName(Regex.escape(local), body) || invokesInsideLambda(Regex.escape(local), body)
            }
        val invokedWhereItStands =
            callsMatching(body, Regex("""(?:\w+\s*)?::\s*$escaped\b\s*(?:\.\s*invoke\s*)?\("""))
        // A reference handed to a call in the same expression - `open(::createSqlDriver)` -
        // is an opening the gate cannot follow: the consumer receives the opener, and
        // whether it calls it is not visible here.
        val handedToACall =
            callsMatching(body, Regex("""[(,]\s*(?:\w+\s*)?::\s*$escaped\b"""))
        return heldAndCalled || invokedWhereItStands || handedToACall
    }

    /**
     * Whether the body calls the given name directly.
     *
     * A callable reference is invoked either by the call operator or by
     * `invoke» — both are a call. The safe call `?.invoke(» is a call too:
     * the reference is nullable, and the file opens the database when it is there.
     */

    private fun callsName(
        escaped: String,
        body: String,
    ): Boolean =
        callsMatching(body, Regex("""(?<![\w.])$escaped\s*(?:<[^<>\n]*>)?\s*\(""")) ||
            callsMatching(body, Regex("""(?<![\w.])$escaped\s*\?*\.\s*invoke\s*\("""))

    /**
     * Whether the body calls what the pattern names.
     *
     * A declaration is not a call: `fun createSqlDriver()` declares a helper of
     * that name, and a helper opens no database. The name is a call when what
     * stands in front of it is not a declaration head.
     */
    private fun callsMatching(
        body: String,
        pattern: Regex,
    ): Boolean = pattern.findAll(body).any { match -> !isDeclarationHead(body, match.range.first) }

    /**
     * Whether the text in front of the given place declares what follows.
     *
     * The declaration head is the text since the last brace or semicolon: the
     * word `fun` with nothing but a name between it and the call names a
     * helper, while `fun helper() = create…` calls one — its parameter list
     * ended before the call — and a call inside a body stands behind a brace.
     */
    private fun isDeclarationHead(
        body: String,
        at: Int,
    ): Boolean {
        val head =
            body
                .substring(0, at)
                .substringAfterLast('{')
                .substringAfterLast('}')
                .substringAfterLast(';')
        val declaration = Regex("""\bfun\b""").find(head) ?: return false
        val between = head.substring(declaration.range.last + 1)
        return !between.contains(')') && !between.contains('=')
    }

    /**
     * The body with the reads of the migration list removed.
     *
     * The factory's one member that opens no database is the migration list, so
     * a read of it must not be reported — not under the factory's own name, not
     * under an alias, and not through a local variable that holds the factory.
     * A local that holds the factory **only** to read the list is a reader; a
     * local that also opens a database is an opening, and then nothing of it is
     * removed.
     */
    private fun withoutTheMigrationRead(
        body: String,
        factoryNames: Set<String>,
    ): String {
        var text = body
        for (name in factoryNames) {
            text = text.replace(Regex("""\b${Regex.escape(name)}\s*\.\s*$READ_ONLY_MEMBER\b"""), "")
        }

        val names = factoryNames.joinToString("|") { Regex.escape(it) }
        for (local in localsOf(text, names)) {
            val read = Regex("""\b${Regex.escape(local)}\s*\.\s*$READ_ONLY_MEMBER\b""")
            val declaration =
                Regex("""\b(?:val|var)\s+$local\s*(?::[^=\n]+)?=\s*(?:$names)\b(?!\s*\()(?!"\s*::)""")
            val rest = text.replace(read, "").replace(declaration, "")
            // The local is a reader only if its declaration and its read were its
            // only uses; anything else is an opening, and it stays.
            if (!Regex("""\b${Regex.escape(local)}\b""").containsMatchIn(rest)) {
                text = rest
            }
        }
        return text
    }

    /**
     * The body with the references to the factory that open nothing removed.
     *
     * A reference to a member of the factory — `AppDatabaseFactory::build` — is
     * not a call: it opens nothing until it is invoked. A reference that is
     * invoked through a local variable stays, because then the file does open a
     * database.
     */
    private fun withoutTheUnusedReference(
        body: String,
        factoryNames: Set<String>,
    ): String {
        var text = body
        val names = factoryNames.joinToString("|") { Regex.escape(it) }
        // The reference is written against the factory itself or against a local
        // that holds it — `AppDatabaseFactory::build` and `factory::build` are the
        // same reference, and both open nothing until they are called.
        val holders = factoryNames + localsOf(text, names)
        for (holder in holders) {
            val escaped = Regex.escape(holder)
            val reference = Regex("""\b(?:val|var)\s+(\w+)\s*(?::[^=\n]+)?=\s*$escaped\s*::\s*\w+""")
            val invoked =
                reference.findAll(text).any { match ->
                    val local = match.groupValues[1]
                    callsName(Regex.escape(local), text) || invokesInsideLambda(Regex.escape(local), text)
                }
            // A reference that is invoked where it stands is called all the same:
            // `AppDatabaseFactory::build.invoke(path)` opens the database.
            val invokedWhereItStands =
                Regex("""\b$escaped\s*::\s*\w+\s*(?:\.\s*invoke\s*)?\(""").containsMatchIn(text)
            // A reference handed to a call in the same expression - `open(AppDatabaseFactory::build)` -
            // is an opening the gate cannot follow: the consumer receives the opener.
            val handedToACall =
                Regex("""[(,]\s*(?:\w+\s*)?$escaped\s*::\s*\w+""").containsMatchIn(text)
            if (!invoked && !invokedWhereItStands && !handedToACall) {
                text = text.replace(Regex("""\b$escaped\s*::\s*\w+"""), "")
            }
        }
        return text
    }

    /**
     * The body with the locals that hold the factory and never use it removed.
     *
     * A local that holds the factory and is never used opens no database: the
     * mention is not a call, the same way a reference to a member is not. A
     * local that is used at all stays — the rule cannot tell what the file does
     * with it, and a file that hands the factory over may open a database with
     * it.
     */
    private fun withoutTheUnusedFactoryHolder(
        body: String,
        factoryNames: Set<String>,
    ): String {
        var text = body
        val names = factoryNames.joinToString("|") { Regex.escape(it) }
        for (local in localsOf(text, names)) {
            val mentions = Regex("""\b${Regex.escape(local)}\b""").findAll(text).count()
            if (mentions <= 1) {
                text =
                    text.replace(
                        Regex("""\b(?:val|var)\s+$local\s*(?::[^=\n]+)?=\s*(?:$names)\b(?!\s*\()(?!"\s*::)"""),
                        "",
                    )
            }
        }
        return text
    }

    /**
     * The local variables that hold the factory under one of the given names.
     *
     * The right-hand side has to be the factory itself: a local that holds a
     * *call* of the factory is not a holder.
     */
    private fun localsOf(
        body: String,
        names: String,
    ): List<String> =
        Regex("""\b(?:val|var)\s+(\w+)\s*(?::[^=\n]+)?=\s*(?:$names)\b(?!\s*\()(?!"\s*::)""")
            .findAll(body)
            .map { it.groupValues[1] }
            .toList()
}

/** The control sources: the seams and the shapes the matcher must tell apart. */
private object SeamControls {
    val uncalled =
        mapOf(
            "an aliased member of the factory" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.build as openDatabase

                fun unrelated() = openNothing()
                """.trimIndent(),
            "an imported member of the factory" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.build

                fun unrelated() = openNothing()
                """.trimIndent(),
            "an imported seam" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun unrelated() = openNothing()
                """.trimIndent(),
            "a nullable reference to an aliased member of the factory" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.build as openDatabase

                val opener: ((String) -> AppDatabase)? = ::openDatabase
                """.trimIndent(),
            "a reference to an imported seam" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                val opener = ::createSqlDriver
                """.trimIndent(),
            "a reference to a builder of Room" to
                """
                import androidx.room3.Room

                val opener = Room::databaseBuilder
                """.trimIndent(),
            "an imported helper of the same name as the builder of Room" to
                """
                import com.singularity.todo.test.databaseBuilder

                fun unrelated() = databaseBuilder()
                """.trimIndent(),
            "an aliased import of a helper of the same name as the builder of Room" to
                """
                import com.singularity.todo.test.databaseBuilder as openDatabase

                fun unrelated() = openDatabase()
                """.trimIndent(),
            "a fully qualified reference to a builder of Room that nobody invokes" to
                """
                val opener = androidx.room3.Room::databaseBuilder
                """.trimIndent(),
            "a reference to a member of the factory that nobody invokes" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                val database = AppDatabaseFactory::build
                """.trimIndent(),
            "a reference to a member of the factory" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                val opener = AppDatabaseFactory::build
                """.trimIndent(),
            "a reference through a local that holds the factory" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                val factory = AppDatabaseFactory
                val opener = factory::build
                """.trimIndent(),
            "a helper of the same name as the seam" to
                """
                package com.singularity.todo.arch

                private fun createSqlDriver(): FakeDriver = FakeDriver()

                fun testSomething() = createSqlDriver()
                """.trimIndent(),
            "a helper of the same name as the seam of the fixture" to
                """
                package com.singularity.todo.arch

                private fun buildInMemoryAppDatabase(): Unit = Unit

                fun testSomething() = buildInMemoryAppDatabase()
                """.trimIndent(),
            "a reference to a member of the factory that is only handed over" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun inspect(opener: Any) = Unit

                fun test() {
                    val opener = AppDatabaseFactory::build
                    inspect(opener)
                }
                """.trimIndent(),
            "a reference through a local that holds the factory that is only handed over" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun inspect(opener: Any) = Unit

                fun test() {
                    val factory = AppDatabaseFactory
                    val opener = factory::build
                    inspect(opener)
                }
                """.trimIndent(),
            "a reference to a builder of Room that is only handed over" to
                """
                import androidx.room3.Room

                fun inspect(opener: Any) = Unit

                fun test() {
                    val opener = Room::databaseBuilder
                    inspect(opener)
                }
                """.trimIndent(),
            "a reference to a seam that is only handed over" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                fun inspect(opener: Any) = Unit

                fun test() {
                    val opener = ::createSqlDriver
                    inspect(opener)
                }
                """.trimIndent(),
            "a helper of the same name as the builder of Room" to
                """
                package com.singularity.todo.arch

                private fun databaseBuilder(): Unit = Unit

                fun testSomething() = databaseBuilder()
                """.trimIndent(),
        )
    val seamOpenings =
        mapOf(
            "the production seam" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(path: String) = AppDatabaseFactory.build(path)
                """.trimIndent(),
            "a seam call in the package that declares it" to
                """
                package com.singularity.todo.core.database

                fun open(driver: SQLiteDriver) = buildInMemoryAppDatabase(driver)
                """.trimIndent(),
            "an aliased import" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory as Factory

                fun open(path: String) = Factory.build(path)
                """.trimIndent(),
            "an aliased member of the factory" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.build as openDatabase

                fun open(path: String) = openDatabase(path)
                """.trimIndent(),
            "an imported member of the factory" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.build

                fun open(path: String) = build(path)
                """.trimIndent(),
            "an aliased seam that opens a database" to
                """
                import com.singularity.todo.core.database.buildInMemoryAppDatabase as openDatabase

                fun open(driver: SQLiteDriver) = openDatabase(driver)
                """.trimIndent(),
            "a factory held in a local name" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(path: String): AppDatabase {
                    val factory = AppDatabaseFactory
                    return factory.build(path)
                }
                """.trimIndent(),
            "a factory used as a receiver" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(path: String) = with(AppDatabaseFactory) { build(path) }
                """.trimIndent(),
            "a wildcard import of the factory" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.*

                fun open(path: String) = build(path)
                """.trimIndent(),
            "a wildcard import of the package" to
                """
                import com.singularity.todo.core.database.contract.*

                fun open(driver: SQLiteDriver) = createSqlDriver()
                """.trimIndent(),
            "a callable reference to a seam in the package that declares it" to
                """
                package com.singularity.todo.core.database

                val opener = ::buildInMemoryAppDatabase

                fun open(driver: SQLiteDriver) = opener()
                """.trimIndent(),
            "a callable reference to an imported seam" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                val opener = ::createSqlDriver

                fun open(driver: SQLiteDriver) = opener()
                """.trimIndent(),
            "a nullable reference to an imported seam" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                val opener: (() -> SQLiteDriver)? = ::createSqlDriver

                fun open() = opener?.invoke()
                """.trimIndent(),
            "a reference to a member of the factory, invoked where it stands" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(path: String) = AppDatabaseFactory::build.invoke(path)
                """.trimIndent(),
            "a reference through a local that holds the factory, invoked where it stands" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun open(path: String) {
                    val factory = AppDatabaseFactory
                    return factory::build.invoke(path)
                }
                """.trimIndent(),
            "a callable reference to a seam, invoked where it stands" to
                """
                package com.singularity.todo.core.database.contract

                val driver = ::createSqlDriver.invoke()
                """.trimIndent(),
            "a callable reference to an imported seam, called through invoke" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                val opener = ::createSqlDriver

                fun open(driver: SQLiteDriver) = opener.invoke()
                """.trimIndent(),
            "a callable reference to an imported seam, invoked through a lambda" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                val opener = ::createSqlDriver

                fun open(driver: SQLiteDriver) {
                    opener.let { it() }
                }
                """.trimIndent(),
            "a backtick-escaped call" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.*

                fun open(path: String) = `build`(path)
                """.trimIndent(),
            "a fully qualified call of the seam" to
                """
                fun open(driver: SQLiteDriver) =
                    com.singularity.todo.core.database.contract.createSqlDriver()
                """.trimIndent(),
            "a reference to a seam handed to a call" to
                """
                import com.singularity.todo.core.database.contract.createSqlDriver

                private fun open(opener: () -> SQLiteDriver) = opener()

                fun open2() = open(::createSqlDriver)
                """.trimIndent(),
            "an escaped alias of the factory" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory as `Factory`

                fun open(path: String) = Factory.build(path)
                """.trimIndent(),
            "a fully qualified reference to the seam" to
                """
                val opener = com.singularity.todo.core.database.contract.createSqlDriver

                fun open(driver: SQLiteDriver) = opener()
                """.trimIndent(),
        )
    val callableReferenceOpenings =
        mapOf(
            "a callable reference to an imported member" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.build as openDatabase

                val opener = ::openDatabase

                fun open(path: String) = opener(path)
                """.trimIndent(),
            "a callable reference to a wildcard-imported member" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.*

                val opener = ::build

                fun open(path: String) = opener(path)
                """.trimIndent(),
            "a nullable reference to an aliased member of the factory" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.build as openDatabase

                val opener: ((String) -> AppDatabase)? = ::openDatabase

                fun open(path: String) = opener?.invoke(path)
                """.trimIndent(),
            "a callable reference invoked through invoke" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory as Factory

                val opener = Factory::build

                fun open(path: String) = opener.invoke(path)
                """.trimIndent(),
            "a callable reference through a local that holds the factory" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                val factory = AppDatabaseFactory
                val opener = factory::build

                fun open(path: String) = opener(path)
                """.trimIndent(),
            "a reference to a member of the factory handed to a call" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                private fun open(opener: (String) -> AppDatabase) = opener("path")

                fun open2() = open(AppDatabaseFactory::build)
                """.trimIndent(),
            "a callable reference invoked through a lambda" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                val opener = AppDatabaseFactory::build

                fun open(path: String) {
                    opener.let { it(path) }
                }
                """.trimIndent(),
        )
    val roomBuilderOpenings =
        mapOf(
            "Room's builder under an alias" to
                """
                import androidx.room3.Room as R

                fun open(name: String) = R.databaseBuilder<AppDatabase>(name)
                """.trimIndent(),
            "an aliased member of Room" to
                """
                import androidx.room3.Room.databaseBuilder as openDatabase

                fun open(name: String) = openDatabase<AppDatabase>(name)
                """.trimIndent(),
            "an imported member of Room" to
                """
                import androidx.room3.Room.databaseBuilder

                fun open(name: String) = databaseBuilder<AppDatabase>(name)
                """.trimIndent(),
            "an imported in-memory builder of Room" to
                """
                import androidx.room3.Room.inMemoryDatabaseBuilder

                fun open() = inMemoryDatabaseBuilder<AppDatabase>()
                """.trimIndent(),
            "a call that follows another declaration" to
                """
                import com.singularity.todo.core.database.contract.*

                fun helper(): Unit = Unit

                fun open(driver: SQLiteDriver) = createSqlDriver()
                """.trimIndent(),
            "a callable reference to a builder of Room, invoked where it stands" to
                """
                import androidx.room3.Room

                val database = Room::databaseBuilder.invoke("name")
                """.trimIndent(),
            "a nullable reference to a builder of Room" to
                """
                import androidx.room3.Room.databaseBuilder as openDatabase

                val opener: ((String) -> AppDatabase)? = ::openDatabase

                fun open(name: String) = opener?.invoke(name)
                """.trimIndent(),
            "a callable reference to a builder of Room" to
                """
                import androidx.room3.Room

                val opener = Room::databaseBuilder

                fun open(name: String) = opener<AppDatabase>(name)
                """.trimIndent(),
            "a fully qualified call of a builder of Room" to
                """
                fun open(name: String) = androidx.room3.Room.databaseBuilder<AppDatabase>(name)
                """.trimIndent(),
            "a wildcard of Room" to
                """
                import androidx.room3.Room.*

                fun open(name: String) = databaseBuilder<AppDatabase>(name)
                """.trimIndent(),
            "a reference to a builder of Room handed to a call" to
                """
                import androidx.room3.Room

                private fun open(opener: () -> AppDatabase) = opener()

                fun open2() = open(Room::databaseBuilder)
                """.trimIndent(),
            "a fully qualified reference to a builder of Room" to
                """
                val opener = androidx.room3.Room::databaseBuilder

                fun open(name: String) = opener<AppDatabase>(name)
                """.trimIndent(),
            "a fully qualified reference to a builder of Room handed to a call" to
                """
                private fun open(opener: () -> AppDatabase) = opener()

                fun open2() = open(androidx.room3.Room::databaseBuilder)
                """.trimIndent(),
            "a callable reference to a builder of Room, invoked through a lambda" to
                """
                import androidx.room3.Room

                val opener = Room::databaseBuilder

                fun open(name: String) {
                    opener.let { it(name) }
                }
                """.trimIndent(),
        )
    val migrationReads =
        mapOf(
            "a read through an alias" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory as Factory

                fun migrations() = Factory.manualMigrations
                """.trimIndent(),
            "a plain read" to
                """
                fun migrations() = AppDatabaseFactory.manualMigrations
                """.trimIndent(),
            "an imported list" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory.manualMigrations

                fun migrations() = manualMigrations
                """.trimIndent(),
            "an import that binds nothing" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory
                """.trimIndent(),
            "a local that holds the factory only to read the list" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun migrations(): List<Migration> {
                    val factory = AppDatabaseFactory
                    return factory.manualMigrations
                }
                """.trimIndent(),
            "a local that holds an aliased factory only to read the list" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory as Factory

                fun migrations(): List<Migration> {
                    val factory = Factory
                    return factory.manualMigrations
                }
                """.trimIndent(),
            "a local that holds the factory and never uses it" to
                """
                import com.singularity.todo.core.database.AppDatabaseFactory

                fun factory() {
                    val held = AppDatabaseFactory
                }
                """.trimIndent(),
            "a declaration of an opening function" to
                """
                private fun createSqlDriver(): Unit = Unit
                """.trimIndent(),
            "a declaration of a builder of Room" to
                """
                fun databaseBuilder(): Unit = Unit
                """.trimIndent(),
            "a declaration of the factory's builder" to
                """
                fun build(): Unit = Unit
                """.trimIndent(),
        )
}
