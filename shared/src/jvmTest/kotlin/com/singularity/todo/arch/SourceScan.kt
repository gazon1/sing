package com.singularity.todo.arch

import java.io.File

/**
 * Shared plumbing for the tests that read Kotlin sources rather than a compiler.
 *
 * ## Why this exists
 *
 * `SyncedWriteEnqueuesTest` and `DroppedResultIsReportedTest` are the same kind of rule — a
 * lexical check over production `commonMain` — and each had grown its own brace matcher, file
 * walker and comment stripper. Two copies of a comment stripper means two sets of bugs in it,
 * and the second one appeared immediately: `DroppedResultIsReportedTest` reported the worked
 * example in `FeatureSlot`'s KDoc, because its stripper was written separately and handled the
 * edge cases differently.
 *
 * Extracted so the third such rule does not write a third one.
 *
 * ## Where the lexer lives
 *
 * The character walk that knows where the code ends is **[KotlinText]**, and
 * only there. This file is the plumbing around it: the roots, the file lists and
 * the two conveniences that read a function body. `KotlinText` used to live
 * here as a private copy; it is now the one implementation, shared with
 * `RunnableTestMember` and with the catalogue in `core/ui`.
 *
 * ## What reading sources costs
 *
 * No type resolution. A receiver's type is whatever its file declares it to be, and a method
 * returning `Result` is whatever the declaring interface says — both are read, not inferred.
 * That is enough to tell `TaskRepository.upsert` from `ChecklistRepository.upsert`, and it is
 * why the dropped-`Result` rule can exist at all: a name-based version is 9 for 9 wrong on this
 * tree.
 *
 * What it cannot do: see an inferred type, a generic helper, a `Result` consumed through
 * reflection, or a failure dropped in a loop where the value itself is used.
 */
internal object SourceScan {
    /**
     * The production root of every module the source-reading gates judge.
     *
     * The database, the pure domain models and the MVI runtime each moved out of `:shared`,
     * and a gate that keeps walking one root does not fail — it walks less code and reports
     * green.
     *
     * The app shells are roots too. `:desktopApp` and `:androidApp` hold production sources of
     * their own, and a gate that judges the focus of the app has to see the shells' code: a
     * focus call in a shell is a focus call like any other, and a scan that does not reach the
     * shells reports green about the code it never read.
     * The roots come from the build, so a module that stops being configured shows up
     * as a missing root rather than as a silently narrower scan.
     */
    fun productionRoots(): List<File> = productionRootList

    private val productionRootList: List<File> by lazy {
        listOfNotNull(
            sourceSetRoot("commonMain.root"),
            sourceSetRoot("coreDomain.root"),
            sourceSetRoot("coreDatabase.root"),
            sourceSetRoot("mvi.root"),
            sourceSetRoot("desktopApp.root"),
            sourceSetRoot("androidApp.root"),
        ).filterNot { it.isTestSourceRoot() }
            .map { File(it, PACKAGE_PATH) }
            .filter { it.isDirectory }
            .distinct()
    }

    /** The path of the package every module's production sources live under. */
    private const val PACKAGE_PATH = "com/singularity/todo"

    /**
     * The source-set roots of every module the source-reading gates judge.
     *
     * A *source set* root — `src/<set>/kotlin` — rather than the package root under it: the
     * source set is what says whether the sources below it are the product's or a test's, and
     * the package root cannot say it (a test source set has the same package path).
     */
    private fun sourceSetRoot(property: String): File? = System.getProperty(property)?.let { File(it) }

    /**
     * Whether the root holds the sources of a *test* rather than of the product.
     *
     * A test source set is exempt by name — `commonTest`, `jvmTest`, `test`, `androidTest` —
     * because a test may ask for the focus: the desktop tests do it on purpose, to prove that
     * a screen does not. A root that is not exempt is production code, and the gates judge it.
     *
     * The name is read from the root's own path — the directory above `kotlin` — so a root
     * that is declared as a test source set is refused whatever it contains.
     */
    private fun File.isTestSourceRoot(): Boolean {
        val segments = path.replace(File.separatorChar, '/').trimEnd('/').split('/')
        val sourceSet = segments.getOrNull(segments.size - 2) ?: return false
        return sourceSet in TEST_SOURCE_SETS
    }

    /** The source sets whose sources are a test's, not the product's. */
    private val TEST_SOURCE_SETS =
        setOf(
            "commonTest",
            "jvmTest",
            "test",
            "androidTest",
            "androidHostTest",
            "hostTest",
        )

    /** Root of `commonMain` for this module, as set by the `jvmTest` task. */
    fun commonMainRoot(): File =
        commonMainRootOrNull()
            ?: error("commonMain.root system property is not set — see the jvmTest task config")

    private fun commonMainRootOrNull(): File? = System.getProperty("commonMain.root")?.let { File(it, PACKAGE_PATH) }

    /**
     * The file at [relativePath], which is relative to `com/singularity/todo/`.
     *
     * Searches every covered module, so a file that moved keeps being read instead of
     * failing the gate that names it.
     */
    fun file(relativePath: String): File =
        productionRoots()
            .asSequence()
            .map { it.resolve(relativePath) }
            .firstOrNull { it.isFile }
            ?: error(
                "$relativePath not found under ${productionRoots().map { it.path }} — " +
                    "the source root this gate reads has moved",
            )

    /** The first file named [name], wherever it sits in a covered module. */
    fun fileNamed(name: String): File =
        productionRoots()
            .asSequence()
            .map { it.resolve(name) }
            .firstOrNull { it.isFile }
            ?: productionRoots()
                .asSequence()
                .flatMap { it.walkTopDown() }
                .firstOrNull { it.isFile && it.name == name }
            ?: error(
                "$name not found under ${productionRoots().map { it.path }} — " +
                    "the source root this gate reads has moved",
            )

    /**
     * Root of this module's `jvmTest` sources, as set by the `jvmTest` task.
     *
     * A property rather than `File("src/jvmTest/kotlin")`, because the task sets
     * `workingDir` to `build/allure-results` so the Allure listener writes where the
     * upload step looks — which made every relative path in every test resolve
     * against a build output directory. `SharedHarnessConventionsTest` walked a path
     * that no longer existed and reported green over zero files; the GenUI corpus
     * tests threw `FileNotFoundException`. Same reason as [commonMainRoot].
     */
    fun jvmTestSourcesRoot(): File = propertyRoot("jvmTestSources.root")

    /**
     * Root of this module's `commonTest` sources, as set by the `jvmTest` task.
     *
     * `commonTest` compiles into `:shared:jvmTest`, so a rule that reads only
     * `jvmTest` would report green over a copy written in `commonTest`. Same
     * property-not-relative-path reason as [jvmTestSourcesRoot].
     */
    fun commonTestSourcesRoot(): File = propertyRoot("commonTestSources.root")

    /** Root of this module's `jvmTest` resources, as set by the `jvmTest` task. */
    fun jvmTestResourcesRoot(): File = propertyRoot("jvmTestResources.root")

    private fun propertyRoot(name: String): File {
        val root =
            System.getProperty(name)
                ?: error("$name system property is not set — see the jvmTest task config")
        return File(root)
    }

    /**
     * Every production `.kt` file: `commonMain`, excluding the shared test doubles.
     *
     * The list is cached. The tree cannot change while the test run is going,
     * and six call sites each re-walked 1,238 files to find out the same thing.
     * The *reading* of those files is a separate cost and is cached separately
     * — see [productionSources].
     */
    fun productionFiles(): List<File> = productionFileList

    /**
     * Production files that are candidates for the synced-write invariants: files under
     * `feature/` that declare a `SyncRepository` dependency.
     *
     * Structural rather than name-based: a collaborator no longer has to be called
     * `*RepositoryImpl` (or anything else) to be scanned — declaring the port is what
     * makes it a synced-write site. `EnqueueSiteIsScannedTest` independently checks that
     * every such candidate is actually covered.
     */
    fun syncedWriteCandidates(): List<File> =
        productionFileList.filter { file ->
            val path = file.path.replace('\\', '/')
            path.contains("/feature/") &&
                Regex("""private val \w+\s*:\s*SyncRepository""")
                    .containsMatchIn(file.readText())
        }

    private val productionFileList: List<File> by lazy {
        productionFilesUnder(productionRoots())
    }

    /**
     * The production `.kt` files under [roots] — the same rule the scan uses.
     *
     * The roots are a parameter so that a gate can read a tree of its own — the fixtures the
     * positive controls read are not the product's sources, but they have to be walked by the
     * same rule the product's sources are walked by, or the control proves nothing.
     */
    fun productionFilesUnder(roots: List<File>): List<File> =
        roots
            .filterNot { it.isTestSourceRoot() }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }.toList() }
            .filterNot { it.isTestDouble() }
            .filterNot { it.isTestSource() }

    /**
     * Whether the file lives in a *test* source set rather than in the product's sources.
     *
     * A test may ask for the focus on purpose — the desktop tests do, to prove that a screen
     * does not take it — and such a file is not a call site of the product's focus policy.
     *
     * The source set is read from the file's own path: the directory named `<set>/kotlin`.
     * A package that happens to be called `test` is not a test source set — the *source set* is
     * what says whether the sources below it are the product's or a test's.
     */
    fun File.isTestSource(): Boolean {
        val path = path.replace(File.separatorChar, '/')
        return TEST_SOURCE_SETS.any { set -> path.contains("/$set/kotlin") }
    }

    /**
     * Every production file, with its comments stripped.
     *
     * Reading the tree and stripping its comments is the expensive half of a
     * scan, and three rules in `DroppedResultIsReportedTest` each needed the
     * whole tree: three reads of 1,238 files and 152,493 lines for one set of
     * facts. One read, one strip, three rules.
     */
    val productionSources: List<StrippedSource> by lazy {
        sourcesUnder(productionRoots())
    }

    /**
     * Every production file under [roots], with its comments stripped.
     *
     * One read, one strip: the reading is the expensive half of a scan, and a gate that asks
     * several questions of the same tree reads it once.
     */
    fun sourcesUnder(roots: List<File>): List<StrippedSource> =
        productionFilesUnder(roots).map {
            StrippedSource(it, KotlinText.stripComments(it.readText()))
        }

    /** One production file and its comment-stripped source. */
    data class StrippedSource(val file: File, val text: String)

    fun File.isTestDouble(): Boolean {
        val path = path.replace(File.separatorChar, '/')
        return path.contains("/test/fakes/") || path.contains("/test/helpers/")
    }

    /**
     * The `{ … }` body beginning at [openIndex], braces balanced, or null.
     *
     * Null when the braces do not balance, which is what an unbalanced source looks like; the
     * caller reads that as "cannot tell" rather than as "nothing here".
     *
     * The braces are matched by [KotlinText], so a brace inside a string, inside a
     * comment or inside the text of a string template does not end the body early.
     * Counting them here is what made **103 function bodies** in 27 files of
     * `:shared` end in the wrong place.
     */
    fun bodyOf(
        source: String,
        openIndex: Int,
    ): String? {
        if (openIndex < 0 || openIndex >= source.length || source[openIndex] != '{') return null
        val close = KotlinText.matchingBrace(source, openIndex)
        if (close < 0) return null
        return source.substring(openIndex + 1, close)
    }

    /** Index of the closing parenthesis matching the one at [openIndex], or -1. */
    fun closingParen(
        source: String,
        openIndex: Int,
    ): Int {
        var depth = 0
        var i = openIndex
        while (i < source.length) {
            when (source[i]) {
                '(' -> {
                    depth++
                }

                ')' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return -1
    }

    /**
     * The `{ … }` body of a function whose parameter list ends at [afterParenIndex].
     *
     * Unlike [bodyOf], this handles Kotlin functions with default parameters correctly:
     * `fun foo(x: Int = default()) { body }` — the `{` is not immediately after `)`.
     * Returns the text inside the braces (without the braces themselves), or null.
     */
    fun methodBody(
        source: String,
        afterParenIndex: Int,
    ): String? {
        var i = afterParenIndex + 1
        while (i < source.length && source[i].isWhitespace()) i++
        return bodyOf(source, i)
    }

    /**
     * Every function declaration in [source] with its stripped body.
     *
     * Declarations are found by scanning [source]; the body is extracted from the
     * comment-stripped source so regexes run against it are comment-safe. Line
     * numbers are 1-based.
     */
    fun methods(source: String): List<Method> {
        val stripped = KotlinText.stripComments(source)
        val declaration = Regex("""(?m)^[ \t]*(?:override |private |internal |suspend )*fun (\w+)\s*\(""")
        val starts = declaration.findAll(stripped).map { it.range.first to it.groupValues[1] }.toList()
        return starts.mapIndexed { index, (strippedOffset, name) ->
            val body = methodBodyFromStripped(stripped, strippedOffset) ?: ""
            val line = stripped.offsetToLine(strippedOffset)
            Method(name, line, body)
        }
    }

    /**
     * A `fun name(...)` block extracted from [source], with the line it starts on so a finding
     * can be jumped to. Line numbers are 1-based.
     */
    data class Method(val name: String, val line: Int, val body: String)

    // ── private helpers ─────────────────────────────────────────────────────────

    /**
     * The body of the function that starts at [funOffset] in [stripped], which must point to
     * the `fun` keyword. Scans forward to the `(` after the name, then to the `{`, then
     * extracts up to the matching `}`.
     *
     * Returns the text inside the braces, or null if the braces do not balance.
     */
    private fun methodBodyFromStripped(
        stripped: String,
        funOffset: Int,
    ): String? {
        var i = funOffset
        // Skip "fun <name>(" — the first '(' after "fun"
        while (i < stripped.length && stripped[i] != '(') i++
        if (i >= stripped.length) return null
        val closeParen = closingParen(stripped, i)
        if (closeParen < 0) return null
        // Find the opening brace
        var j = closeParen + 1
        while (j < stripped.length && stripped[j].isWhitespace()) j++
        if (j >= stripped.length || stripped[j] != '{') return null
        // Extract body using bodyOf on the stripped source
        return bodyOf(stripped, j)
    }

    private fun String.offsetToLine(offset: Int): Int =
        if (offset <= 0) 1 else substring(0, offset).count { it == '\n' } + 1
}
