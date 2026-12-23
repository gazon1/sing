package com.singularity.mvi.consumer

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The library's public surface, checked from the consumer's side.
 *
 * Three properties, all of them things a consumer depends on and none of them
 * visible in a compile error:
 *
 * 1. **The published top-level declarations are exactly the documented ones.** A new
 *    public top-level type in `:mvi` is a promise to every consumer, and a promise
 *    nobody wrote down is a promise nobody made. The list below is that written-down
 *    promise.
 * 2. **The helpers stay helpers.** `updateState`, `emit`, `catchTo` and their
 *    neighbours are the base ViewModel's own instruments. A consumer that could
 *    reach them would write state behind the ViewModel's back, which is the exact
 *    defect the base class's private state holder exists to prevent.
 * 3. **The fixture reaches nothing else.** An import of an application type would
 *    mean the consumer is not independent after all.
 *
 * The scan reads the sources, because that is where the visibility is written. It
 * runs on the JVM: it is a check of the tree, not of the library's behaviour, and
 * one target is enough to say something true about it.
 *
 * It reads **every production source set** of the library — `commonMain` and the
 * platform roots (`jvmMain`, `androidMain`, …) alike. The library is a
 * multiplatform one, and a public type written in a platform root is published to
 * exactly the consumers a `commonMain` type is; a scan that read only `commonMain`
 * would keep saying the surface was the documented nine while a tenth type sat in
 * `androidMain`, waiting to be published.
 *
 * ## What a declaration is identified by
 *
 * A published declaration is identified by **its kind and its fully qualified
 * name** — the package it is written in and the name it is declared under. Not by
 * its simple name.
 *
 * The simple name is not an identity. Two public types that share a simple name in
 * different packages are two published types, and a scan that counts them by
 * simple name reports one: the second one then hides behind the first, and a new
 * public type in an internal package passes the check without anybody noticing.
 * The same is true of the kind — a published function is not a published type, and
 * a scan that cannot tell them apart cannot say what the surface grew by.
 *
 * The one place where two declarations *are* one is an `expect`/`actual` pair: the
 * same type written once for the common source set and once for a platform one.
 * Those two have the same kind and the same fully qualified name, so they collapse
 * into one entry — by identity, not by coincidence.
 *
 * ## What the scan covers — and what it does not
 *
 * The scan reads declarations that *start a line*: the top-level ones. That is the
 * whole of its reach, and the limit is deliberate rather than accidental. A line may
 * hold more than one declaration — the ones after a semicolon are read as well, and
 * a declaration that follows a semicolon is a top-level declaration all the same.
 *
 * - **Covered:** every public top-level declaration — a type, a function, a property,
 *    an extension — in every production source set.
 * - **Not covered:** a public member declared *inside* a published type, and a type
 *    nested in one. The one member-level check is the named-helper list below, which
 *    is read member by member in `MviViewModel.kt`.
 *
 * The scan reads a declaration through what is written in front of it. An annotation
 * is not a declaration — `@JvmName("specialName") fun specialName()` declares
 * `specialName` — and a modifier on a line of its own still writes the visibility of
 * the declaration below it: `internal` on one line and `fun hidden()` on the next are
 * one declaration written on two lines.
 *
 * A line can also hold more than one declaration. Kotlin allows
 * `public val published = 1; public val undocumented = 2`, and the second one is
 * published exactly as the first is. The scan reads every declaration of a line, so a
 * declaration written after a semicolon cannot slip past the check. What separates
 * two declarations is a semicolon *outside* a literal and outside a comment: a
 * semicolon inside a string is part of the string, and a keyword inside a comment is
 * prose. Both are masked out before the line is read.
 *
 * And the scan **fails when it cannot read a line**. A top-level line that holds a
 * declaration keyword and that the scan cannot classify is a finding, not a silence:
 * a check that skips what it does not understand reports a surface smaller than the
 * published one, and the promise it makes is then false in the only direction that
 * matters. A form the scan does not read yet is a red build until the scan learns it
 * — a cost worth paying for a check whose whole job is to notice that the surface
 * grew.
 *
 * So the promise this test pins is the **list of published top-level declarations**,
 * each by its kind and its fully qualified name, and the guide says the same.
 * Pinning the *complete* public API — every member of every type, read from the
 * compiler rather than from the text — needs compiler metadata, not a regex that
 * keeps growing. `:mvi` is an internal module today, so the promise it makes is the
 * one this check can actually keep.
 */
class ConsumerApiVisibilityTest {
    /**
     * The published top-level API of `:mvi` — the whole list, by kind and by fully
     * qualified name.
     *
     * The package is part of the entry, and it is not decoration: a list written by
     * simple name counts two types that share one name as one, and an undocumented
     * public type then hides behind a documented one. The kind is part of it for the
     * same reason — a published function is not a published type.
     */
    private val expectedApi =
        listOf(
            PublishedApi(DeclarationKind.TYPE, "com.singularity.todo.core.ui.EventBus"),
            PublishedApi(DeclarationKind.TYPE, "com.singularity.todo.core.ui.IntentActions"),
            PublishedApi(DeclarationKind.TYPE, "com.singularity.todo.core.ui.MviDiagnostics"),
            PublishedApi(DeclarationKind.TYPE, "com.singularity.todo.core.ui.MviEvent"),
            PublishedApi(DeclarationKind.TYPE, "com.singularity.todo.core.ui.MviFailure"),
            PublishedApi(DeclarationKind.TYPE, "com.singularity.todo.core.ui.MviIntent"),
            PublishedApi(DeclarationKind.TYPE, "com.singularity.todo.core.ui.MviLogLevel"),
            PublishedApi(DeclarationKind.TYPE, "com.singularity.todo.core.ui.MviViewModel"),
            PublishedApi(DeclarationKind.TYPE, "com.singularity.todo.core.ui.NoOpMviDiagnostics"),
        )

    /** The members of `MviViewModel` that belong to a subclass, not to a consumer. */
    private val internalHelpers =
        listOf(
            "catchTo",
            "currentState",
            "emit",
            "emitError",
            "setState",
            "tryEmit",
            "updateState",
            "vmScope",
        )

    @Test
    fun `the library publishes exactly the documented top-level declarations`() {
        assertEquals(
            expectedApi.sortedWith(PUBLISHED_ORDER),
            publishedApi(libraryRoots()),
            "the published top-level declarations changed — write the new one down in the guide, " +
                "or make it internal. (The scan sees the top level only: a public member added " +
                "inside a published type is outside its reach.)",
        )
    }

    @Test
    fun `the scan is given the source-set root, not one source set`() {
        val root = librarySourceRoot()

        assertTrue(
            !root.name.endsWith("Main"),
            "the scan must be given the library's source-set root — a root that IS a source set " +
                "cannot see its platform siblings, and the surface it reports is then the half of " +
                "the surface nobody looked at",
        )
        assertTrue(
            libraryRoots().isNotEmpty(),
            "the scan found no production source set under $root — the path the build script " +
                "passes must be the library's source-set root",
        )
    }

    @Test
    fun `a public declaration in a platform source root is detected`() {
        // The regression this test exists for: a scan that reads only `commonMain`
        // cannot see a type published from `jvmMain` or `androidMain`, so the check
        // would stay green while the real surface grew.
        val tree = Files.createTempDirectory("mvi-source-roots").toFile()
        try {
            val common = File(tree, "commonMain/kotlin").apply { mkdirs() }
            val jvm = File(tree, "jvmMain/kotlin").apply { mkdirs() }
            val android = File(tree, "androidMain/kotlin").apply { mkdirs() }
            val testSources = File(tree, "commonTest/kotlin").apply { mkdirs() }
            File(common, "Shared.kt").writeText("package com.example.shared\n\nclass SharedType\n")
            File(jvm, "JvmType.kt").writeText("package com.example.jvm\n\nclass JvmType\n")
            File(android, "AndroidType.kt")
                .writeText("package com.example.android\n\ninternal class AndroidType\n")
            File(testSources, "TestType.kt").writeText("package com.example.test\n\nclass TestType\n")

            val roots = productionRoots(tree)
            assertEquals(
                listOf("androidMain", "commonMain", "jvmMain"),
                roots.map { it.name },
                "a platform source root must be part of the scan — the library publishes to the " +
                    "JVM and Android targets too",
            )

            assertEquals(
                listOf(
                    PublishedApi(DeclarationKind.TYPE, "com.example.jvm.JvmType"),
                    PublishedApi(DeclarationKind.TYPE, "com.example.shared.SharedType"),
                ),
                publishedApi(roots),
                "a public type in a platform source root is published and must be seen; an " +
                    "internal one is not, and a test source set is not published at all",
            )
        } finally {
            tree.deleteRecursively()
        }
    }

    @Test
    fun `two public types with the same simple name in different packages are two types`() {
        // The regression this test exists for: a scan that records the simple name
        // alone counts `EventBus` in the published package and `EventBus` in an
        // internal package as one declaration, and a new public type hides behind
        // the one already published.
        val tree = Files.createTempDirectory("mvi-simple-names").toFile()
        try {
            val common = File(tree, "commonMain/kotlin").apply { mkdirs() }
            File(common, "Published.kt")
                .writeText("package com.singularity.todo.core.ui\n\nclass EventBus\n")
            File(common, "Internal.kt")
                .writeText("package com.singularity.todo.core.ui.internal\n\nclass EventBus\n")

            assertEquals(
                listOf(
                    PublishedApi(DeclarationKind.TYPE, "com.singularity.todo.core.ui.EventBus"),
                    PublishedApi(
                        DeclarationKind.TYPE,
                        "com.singularity.todo.core.ui.internal.EventBus",
                    ),
                ),
                publishedApi(listOf(common)),
                "two types that share a simple name in different packages are two published " +
                    "types — a scan that counts them by simple name lets an undocumented public " +
                    "type hide behind a documented one",
            )
        } finally {
            tree.deleteRecursively()
        }
    }

    @Test
    fun `an expect and its actual are one published type`() {
        // The one place where two declarations are one: the same type written for
        // the common source set and for a platform one. They collapse because their
        // kind and their fully qualified name are the same, not because their
        // simple name happens to be.
        val tree = Files.createTempDirectory("mvi-expect-actual").toFile()
        try {
            val common = File(tree, "commonMain/kotlin").apply { mkdirs() }
            val jvm = File(tree, "jvmMain/kotlin").apply { mkdirs() }
            File(common, "Shared.kt")
                .writeText("package com.singularity.todo.core.ui\n\nexpect class Shared\n")
            File(jvm, "Shared.kt")
                .writeText("package com.singularity.todo.core.ui\n\nactual class Shared\n")

            assertEquals(
                listOf(PublishedApi(DeclarationKind.TYPE, "com.singularity.todo.core.ui.Shared")),
                publishedApi(listOf(common, jvm)),
                "an `expect` and its `actual` are one published type written twice — the identity " +
                    "of a declaration is its kind and its fully qualified name",
            )
        } finally {
            tree.deleteRecursively()
        }
    }

    @Test
    fun `the scan tells a type from a function and a property`() {
        // A type, a function and a property are three different published
        // declarations. A scan that does not tell them apart cannot say what the
        // published surface grew by.
        val declarations =
            declarationsIn(
                listOf(
                    "package com.singularity.todo.core.ui",
                    "class Contract",
                    "fun helper() = Unit",
                    "val version: Int = 1",
                    "var counter: Int = 0",
                ),
            )

        assertEquals(
            listOf(
                "com.singularity.todo.core.ui.Contract" to DeclarationKind.TYPE,
                "com.singularity.todo.core.ui.counter" to DeclarationKind.PROPERTY,
                "com.singularity.todo.core.ui.helper" to DeclarationKind.FUNCTION,
                "com.singularity.todo.core.ui.version" to DeclarationKind.PROPERTY,
            ),
            declarations.map { it.qualifiedName to it.kind }.sortedBy { it.first },
            "every top-level declaration must be seen, named the way it is published, and " +
                "typed as the kind it is",
        )
    }

    @Test
    fun `the scan reads the visibility of a top-level type`() {
        val declarations =
            declarationsIn(
                listOf(
                    "package com.singularity.todo.core.ui",
                    "internal class Hidden",
                    "class Visible",
                    "data object AlsoVisible",
                    "private value class Mine",
                ),
            )

        assertEquals(
            listOf(
                "com.singularity.todo.core.ui.AlsoVisible" to Visibility.PUBLIC,
                "com.singularity.todo.core.ui.Hidden" to Visibility.INTERNAL,
                "com.singularity.todo.core.ui.Mine" to Visibility.PRIVATE,
                "com.singularity.todo.core.ui.Visible" to Visibility.PUBLIC,
            ),
            declarations.map { it.qualifiedName to it.visibility }.sortedBy { it.first },
            "the scan must see the modifier in front of a declaration — a scan that " +
                "reports everything as public reports an internal type as published",
        )
    }

    @Test
    fun `the scan reads a fun interface and an extension by their declared names`() {
        // The reach of the scan, stated as a test: a `fun interface` is a top-level
        // type, and an extension is published API like anything else. A scanner that
        // misses either would let a new public declaration through unnoticed — the
        // first because the line does not match at all, the second because it would
        // report the receiver type (`CoroutineScope`) instead of the name.
        val declarations =
            declarationsIn(
                listOf(
                    "fun interface Contract",
                    "fun CoroutineScope.launchSomething() = Unit",
                    "val CoroutineScope.counter: Int get() = 0",
                    "class Plain",
                ),
            )

        assertEquals(
            listOf(
                "Contract" to Visibility.PUBLIC,
                "launchSomething" to Visibility.PUBLIC,
                "counter" to Visibility.PUBLIC,
                "Plain" to Visibility.PUBLIC,
            ),
            declarations.map { it.name to it.visibility },
            "every top-level declaration must be seen, and named the way it is declared",
        )
    }

    @Test
    fun `the scan reads a declaration that carries an annotation`() {
        // The reach of the scan, stated as a test: an annotation is not a
        // declaration. A scanner that stops at the annotation reports a surface
        // smaller than the published one, and the declaration it missed is
        // published all the same.
        val declarations =
            declarationsIn(
                listOf(
                    "@JvmName(\"specialName\") fun specialName() = Unit",
                    "@OptIn(ExperimentalAtomicApi::class) class Atomic",
                ),
            )

        assertEquals(
            listOf(
                "specialName" to Visibility.PUBLIC,
                "Atomic" to Visibility.PUBLIC,
            ),
            declarations.map { it.name to it.visibility },
            "an annotation in front of a declaration must not hide it — the declaration behind " +
                "the annotation is published like any other",
        )
    }

    @Test
    fun `a modifier on a line of its own belongs to the declaration below it`() {
        // One declaration written on two lines. Reading the declaration without
        // the modifier above it reports an internal type as published — a false
        // promise, and the direction the check exists to prevent.
        val declarations =
            declarationsIn(
                listOf(
                    "internal",
                    "fun hidden() = Unit",
                    "public",
                    "fun shown() = Unit",
                ),
            )

        assertEquals(
            listOf(
                "hidden" to Visibility.INTERNAL,
                "shown" to Visibility.PUBLIC,
            ),
            declarations.map { it.name to it.visibility },
            "a modifier on a line of its own still writes the visibility of the declaration below it",
        )
    }

    @Test
    fun `a declaration the scan cannot classify is reported`() {
        // The fail-closed half of the contract: a top-level line that declares
        // something and that the scan does not understand is a finding. A
        // scanner that skips it silently reports a surface smaller than the
        // published one, and the check says nothing about the gap.
        val unreadable =
            unreadableIn(
                listOf(
                    "context(Logger) fun logged() = Unit",
                    "public class Known",
                    "package com.singularity.todo.core.ui",
                    "}",
                ),
            )

        assertEquals(
            listOf("context(Logger) fun logged() = Unit"),
            unreadable,
            "a top-level declaration the scan cannot read must be reported — a scanner that skips " +
                "it reports a surface smaller than the published one",
        )
    }

    @Test
    fun `a declaration whose name is on the next line is reported`() {
        // The adversarial fixture for the layout the scan cannot join: the
        // keyword on one line and the name on the next. A scan that reads only
        // the first line sees a declaration with no name — and a scan that
        // skips it reports a surface smaller than the published one.
        val unreadable =
            unreadableIn(
                listOf(
                    "class",
                    "    Split",
                ),
            )

        assertEquals(
            listOf("class"),
            unreadable,
            "a declaration the scan cannot read must be reported, not skipped — the keyword alone " +
                "declares something",
        )
    }

    @Test
    fun `a declaration written over several lines is read`() {
        // The other end of the same question: a declaration whose body starts
        // on the next line is still one declaration, and the name on the first
        // line is the name it is published under.
        val declarations =
            declarationsIn(
                listOf(
                    "class Published(",
                    "    val counter: Int,",
                    ")",
                    "typealias Alias = Published",
                ),
            )

        assertEquals(
            listOf(
                "Published" to Visibility.PUBLIC,
                "Alias" to Visibility.PUBLIC,
            ),
            declarations.map { it.name to it.visibility },
            "a declaration that continues on the next line is one declaration, and a type alias is " +
                "a published declaration like any other",
        )
    }

    @Test
    fun `two declarations on one line are both read`() {
        // Kotlin allows several declarations on one line. A scan that reads one
        // declaration per line reads the first and misses the second — and the
        // declaration it missed is published all the same. This is the hole the
        // ratchet exists to close: a public declaration added to the library on
        // the same line as another one has to fail the check.
        val declarations =
            declarationsIn(
                listOf(
                    "public val published = 1; public val undocumented = 2",
                ),
            )

        assertEquals(
            listOf(
                "published" to Visibility.PUBLIC,
                "undocumented" to Visibility.PUBLIC,
            ),
            declarations.map { it.name to it.visibility },
            "both declarations of the line are published, so both must be read",
        )
    }

    @Test
    fun `a declaration after a semicolon that the scan cannot read is reported`() {
        // The fail-closed half, applied to the second declaration of a line: the
        // scan reports the line it could not read, whatever position the
        // unreadable declaration sits in.
        val unreadable =
            unreadableIn(
                listOf(
                    "public val known = 1; context(Logger) fun logged() = Unit",
                ),
            )

        assertEquals(
            listOf("public val known = 1; context(Logger) fun logged() = Unit"),
            unreadable,
            "a declaration the scan cannot read must be reported, wherever it stands on the line",
        )
    }

    @Test
    fun `a semicolon inside a string does not split a declaration`() {
        // The adversarial fixture for the split: a semicolon that is part of a
        // string separates nothing, and the declaration it looks like is not
        // there. A split that ignores literals reports a declaration that does
        // not exist and misses one that does.
        val declarations =
            declarationsIn(
                listOf(
                    "public val sep = \"; public val sneaky = 1\"",
                ),
            )

        assertEquals(
            listOf("sep" to Visibility.PUBLIC),
            declarations.map { it.name to it.visibility },
            "a semicolon inside a string is part of the string — the declaration it looks like is not there",
        )
    }

    @Test
    fun `a keyword inside a comment declares nothing`() {
        // The other half of the same question: a comment is prose, and a keyword
        // in prose declares nothing. A scan that reads the comment reports a
        // surface larger than the published one.
        val line = "public val sep = 1 // ; public val sneaky = 2"

        assertEquals(
            listOf("sep" to Visibility.PUBLIC),
            declarationsIn(listOf(line)).map { it.name to it.visibility },
            "a keyword inside a comment declares nothing",
        )

        assertTrue(
            unreadableIn(listOf(line)).isEmpty(),
            "a comment is prose — the scan must not report a declaration it found in one",
        )
    }

    @Test
    fun `two members on one line are both read`() {
        // The same hole, in the members: a helper that was made public after a
        // semicolon is a public helper, and the check that says the helpers are
        // not public has to see it.
        val file = Files.createTempFile("mvi-members", ".kt").toFile()
        try {
            file.writeText(
                "package com.singularity.todo.core.ui\n" +
                    "class Holder {\n" +
                    "    private val first = 1; val second = 2\n" +
                    "}\n",
            )

            val members = ApiSurfaceScan.memberDeclarations(file)

            assertEquals(
                listOf(
                    "first" to Visibility.PRIVATE,
                    "second" to Visibility.PUBLIC,
                ),
                members.map { it.name to it.visibility },
                "a member written after a semicolon is a member all the same",
            )
        } finally {
            file.delete()
        }
    }

    @Test
    fun `a top-level line the scan cannot read is a finding`() {
        // The same rule, applied to the library itself: the check fails when it
        // cannot read the surface, rather than reporting a smaller one.
        val unreadable =
            libraryFiles(libraryRoots()).flatMap { file ->
                unreadableIn(file.readLines()).map { "${file.name}: $it" }
            }

        assertTrue(
            unreadable.isEmpty(),
            "the scan could not read these top-level lines, so it cannot say what the published " +
                "surface is — write the declaration in a form the scan reads, or teach the scan " +
                "that form: $unreadable",
        )
    }

    @Test
    fun `the helpers of the base class are not public`() {
        val base =
            requireNotNull(libraryFile("com/singularity/todo/core/ui/MviViewModel.kt")) {
                "the base class is where the helpers live, in one of ${libraryRoots()}"
            }

        val offenders =
            ApiSurfaceScan
                .memberDeclarations(base)
                .filter { it.name in internalHelpers && it.visibility == Visibility.PUBLIC }
                .map { it.name }
                .sorted()

        assertTrue(
            offenders.isEmpty(),
            "these are the ViewModel's own instruments and must not be public: $offenders",
        )
    }

    @Test
    fun `the fixture imports nothing outside the published API`() {
        val allowed =
            expectedApi
                .filter { it.kind == DeclarationKind.TYPE }
                .map { it.qualifiedName }
                .toSet()

        val imported =
            fixtureFiles()
                .flatMap { file ->
                    file.readLines().mapNotNull { line ->
                        IMPORT.find(line)?.groupValues?.get(1)
                    }
                }.filter { it.startsWith("com.singularity.") }
                // The fixture's own package: its types live next to each other, so
                // an import of one of them is a sentence, not a reach.
                .filterNot { it.startsWith("$FIXTURE_PACKAGE.") }
                .distinct()
                .sorted()

        imported.forEach { name ->
            assertTrue(
                name in allowed,
                "$name is not part of the library's published API — the fixture must reach the " +
                    "application for nothing",
            )
        }
    }

    // ── the sources ──────────────────────────────────────────────────────────

    /** A published declaration, named the way it is published. */
    private data class PublishedApi(val kind: DeclarationKind, val qualifiedName: String)

    private fun librarySourceRoot(): File =
        File(
            requireNotNull(System.getProperty("mvi.consumer.mviSourceRoot")) {
                "mvi.consumer.mviSourceRoot is not set — the build script passes the path to the library's sources"
            },
        )

    /**
     * The production source sets of a library tree: `commonMain`, `jvmMain`,
     * `androidMain`, and every other root whose name ends in `Main`.
     *
     * The rule is the name, not a list: a source set that holds tests ends in `Test`,
     * and one that holds production code ends in `Main`. A list written down here
     * would go stale the day a platform is added, and a stale list is a scan that
     * quietly stopped looking.
     */
    private fun productionRoots(sourceRoot: File): List<File> =
        sourceRoot
            .listFiles()
            ?.filter { it.isDirectory && it.name.endsWith("Main") }
            ?.sortedBy { it.name }
            ?: emptyList()

    /** The production source sets of the library this fixture consumes. */
    private fun libraryRoots(): List<File> = productionRoots(librarySourceRoot())

    /** A file of the library, looked up in every production source set. */
    private fun libraryFile(relativePath: String): File? =
        libraryRoots()
            .asSequence()
            .flatMap { root -> root.walkTopDown().filter { it.isFile } }
            .firstOrNull { file -> file.path.endsWith(relativePath) }

    private fun fixtureRoot(): File =
        File(
            requireNotNull(System.getProperty("mvi.consumer.fixtureRoot")) {
                "mvi.consumer.fixtureRoot is not set — the build script passes the path to the fixture's sources"
            },
        )

    private fun libraryFiles(roots: List<File>): List<File> =
        roots.flatMap { root -> root.walkTopDown().filter { it.extension == "kt" }.toList() }

    private fun fixtureFiles(): List<File> = fixtureRoot().walkTopDown().filter { it.extension == "kt" }.toList()

    /**
     * Every top-level declaration of the library, with its visibility.
     *
     * A declaration at the start of a line is a top-level one; a member is indented.
     * Visibility is the modifier when there is one, and public when there is not —
     * Kotlin's default, and the reason "no modifier" has to be read as public here.
     */
    private fun libraryDeclarations(roots: List<File>): List<Declaration> =
        libraryFiles(roots).flatMap { file -> declarationsIn(file.readLines()) }

    /**
     * The published API of a library tree: every public top-level declaration,
     * once each.
     *
     * "Once each" is by **kind and fully qualified name**, not by simple name: an
     * `expect` and its `actual` are one declaration written twice, while two types
     * that share a simple name in different packages are two.
     */
    private fun publishedApi(roots: List<File>): List<PublishedApi> =
        libraryDeclarations(roots)
            .filter { it.visibility == Visibility.PUBLIC }
            .distinctBy { it.kind to it.qualifiedName }
            .map { PublishedApi(it.kind, it.qualifiedName) }
            .sortedWith(PUBLISHED_ORDER)

    /**
     * The top-level declarations of a piece of source, with their visibility.
     *
     * Over text rather than over files, so the scan itself can be asked what it
     * sees: a scanner that reports every declaration as public passes against a
     * library that has no internal type, and fails the day one is added.
     */
    private fun declarationsIn(lines: List<String>): List<Declaration> = ApiSurfaceScan.scan(lines).declarations

    /**
     * The top-level lines the scan could not read.
     *
     * A line that declares something and that the scan cannot classify is a
     * line the scan cannot make a promise about. Reporting it is what turns
     * the scan from a list that can shrink silently into a check that fails
     * when the published surface grows.
     */
    private fun unreadableIn(lines: List<String>): List<String> = ApiSurfaceScan.scan(lines).unreadable

    private companion object {
        /** The fixture's own package — the one root it may reach without a library. */
        const val FIXTURE_PACKAGE = "com.singularity.mvi.consumer"

        val IMPORT = Regex("""^\s*import\s+([\w.]+)""")

        /**
         * The order the published API is compared in: by qualified name, then by
         * kind, so that the comparison does not depend on the order the files were
         * read in.
         */
        val PUBLISHED_ORDER = compareBy<PublishedApi>({ it.qualifiedName }, { it.kind })
    }
}
