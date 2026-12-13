package com.singularity.todo.arch

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.container.KoScope
import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import com.mohamedrejeb.richeditor.model.RichTextState
import com.singularity.todo.core.ui.rich.EditorSession
import org.junit.jupiter.api.Tag
import java.io.File
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The rich-text engine is named by one package, and by nothing else.
 *
 * ## What the rule is protecting
 *
 * The editor library is a stateful document model: a mutable tree, a history, a
 * serialiser, a set of `internal` classes. A feature that reaches for it directly
 * does not merely "use the library" — it binds its persistence and its domain to a
 * mutable tree that the library owns, and every consumer then has to know how that
 * tree serialises. The erosion happens one import at a time, and each import looks
 * local: a ViewModel wants to read the note's text, a repository wants to convert a
 * body, a screen wants to know whether a link is selected. Each one compiles.
 *
 * The shared package `core/ui/rich` is the adapter: `EditorSession` owns the
 * library's state, `RichTextCodec` owns its serialiser, `RichTextSurfaces` owns its
 * composables. A feature asks the adapter for HTML, for Markdown, for a session and
 * for a surface — and never learns what the library calls any of them.
 *
 * ## The two rules
 *
 * **One: only the adapter names the library.** A production file outside
 * `core/ui/rich` that imports `com.mohamedrejeb.richeditor.*` — or names a type of
 * it in full — is an offender.
 *
 * **Two: only the adapter reaches for the session's state.** The session keeps the
 * library's state private, and the gate checks that it stays that way: no
 * production file outside the adapter may name the state, and the session itself
 * may not hand it out through any member. Without the second rule, the first one
 * would be a half-measure: a session that exposed its state under any other name
 * would let a feature write to the document behind the session's back.
 *
 * ## Why a package and not a module
 *
 * A module boundary would be stronger, and it is not needed yet. The library is
 * declared as `implementation` in `:shared`, so it is not on the compile classpath of
 * anything that consumes `:shared`: outside the module, the compiler refuses the
 * import and the rule holds without a gate. Inside `:shared` the library is reachable
 * from every source set, and that is exactly where the gate is needed. A new module
 * would add a build file, a dependency edge and a publishing story for a boundary
 * that one package already draws — and the package is what the documentation, the
 * skill and the imports already point at.
 *
 * ## Where the packages come from
 *
 * From the **declaration**, not from the path. A file whose path does not mirror
 * its package is still in the package it declares, and a gate that read the path
 * would file it under the wrong bucket — which is how a rule passes a file it
 * should have caught. The fixtures below are deliberately filed that way, so the
 * rule is exercised on them.
 *
 * ## The positive control
 *
 * The control runs the *real* extraction over *real* files: the fixtures in
 * `shared/src/jvmTest/fixtures/arch/rich-text/` are scanned by the same Konsist
 * scope and judged by the same predicate as the production tree. A control that
 * only calls the predicate with a made-up package name proves that the predicate
 * says what it says, and not that the scan finds the file that breaks the rule —
 * see ADR `2026-10-05-no-direct-dispatchers-rule-was-a-no-op`, where a rule that
 * could not fire for any input shipped registered and green.
 */
@Tag("fast")
class RichTextVendorBoundaryTest {
    @Test
    fun `only the adapter package names the editor library`() {
        val offenders =
            productionFiles().mapNotNull { file ->
                val references = vendorReferences(file)
                if (references.isEmpty()) {
                    null
                } else if (isOffender(file.declaredPackage(), references)) {
                    "`${file.declaredPackage()}: `${references.joinToString()}"
                } else {
                    null
                }
            }

        assertEquals(
            emptyList(),
            offenders,
            "these production files name `$VENDOR_PREFIX outside the adapter package " +
                "`$ADAPTER_PACKAGE. The library's state, its history and its serialiser are " +
                "the adapter's business: use EditorSession, RichTextCodec and " +
                "RichTextContent instead of RichTextState, and let the adapter convert. " +
                "Offenders:\n" + offenders.joinToString("\n") { "  - $it" },
        )
    }

    @Test
    fun `the adapter package still names the editor library`() {
        // Without this, emptying the adapter would make the rule above vacuously
        // true: no file would be an offender because nothing would import anything.
        val adapterFiles =
            productionFiles().filter { file ->
                val pkg = file.declaredPackage()
                pkg == ADAPTER_PACKAGE || pkg.startsWith("$ADAPTER_PACKAGE.")
            }

        assertTrue(adapterFiles.isNotEmpty(), "no file in `$ADAPTER_PACKAGE was found in the scan")
        assertTrue(
            adapterFiles.any { file -> vendorReferences(file).isNotEmpty() },
            "no file in `$ADAPTER_PACKAGE names `$VENDOR_PREFIX any more, so the adapter is " +
                "empty and the rule is not measuring the boundary it claims to hold",
        )
    }

    @Test
    fun `the scan reads the production tree`() {
        // A scan over nothing is green exactly like a scan over everything. The
        // adapter's own file is the proof that the commonMain roots were read, and a
        // file outside it is the proof that the scan is not only the adapter.
        val files = productionFiles()

        assertTrue(files.size > 100, "the scan read only `${files.size} files")
        assertTrue(
            files.any { file -> file.declaredPackage() == ADAPTER_PACKAGE },
            "the adapter package was not found in the scan",
        )
        assertTrue(
            files.any { file -> file.declaredPackage() != ADAPTER_PACKAGE },
            "the scan read the adapter and nothing else",
        )
    }

    @Test
    fun `the scan reads every production root that can name the library`() {
        // A scan over less code reports green exactly like a scan over all of it.
        //
        // The roots are named HERE, and not read from the property the build
        // hands over: a root dropped from that property would take the
        // expectation with it, and the control would watch nothing at all. The
        // list is the answer the gate is supposed to be measuring against, and
        // the build's list is the answer it is actually measuring.
        val scanned = productionFiles().map { file -> file.path }
        val root = repoRoot()

        EXPECTED_PRODUCTION_ROOTS.forEach { relative ->
            val absolute = root.resolve(relative).path
            assertTrue(
                scanned.any { path -> path.startsWith(absolute) },
                "the scan read no file under `$relative — the gate cannot see a file " +
                    "it did not read, and a root that is not scanned reports green about " +
                    "less code than the build has",
            )
        }
    }

    @Test
    fun `no declared production root is empty`() {
        // A root that holds no file — a path that does not exist, a source set
        // that moved — is a root the scan reads nothing from, and it reads it
        // silently. The scan over the whole tree then looks complete and is not.
        platformScopes.forEach { (root, scope) ->
            assertTrue(
                scope.files.isNotEmpty(),
                "the production root `$root holds no file — the scan reads it and finds " +
                    "nothing, and a root that holds nothing is a root that is not scanned",
            )
        }

        val commonFiles = CommonMainKonsistScope.scope.files.map { file -> file.path }
        CommonMainKonsistScope.roots.forEach { root ->
            assertTrue(
                commonFiles.any { path -> path.startsWith(root) },
                "the commonMain root `$root holds no file — the scan reads it and finds " +
                    "nothing, and a root that holds nothing is a root that is not scanned",
            )
        }
    }

    @Test
    fun `the rule catches a real file outside the adapter`() {
        // The positive control, run over real files: the fixture that imports the
        // library outside the adapter has to be caught.
        val files = fixtureFiles()
        val offenders =
            files.filter { file ->
                val references = vendorReferences(file)
                references.isNotEmpty() && isOffender(file.declaredPackage(), references)
            }

        assertTrue(
            offenders.any { file -> file.name.removeSuffix(".kt") == "VendorImportOutsideAdapterFixture" },
            "the fixture that imports `$VENDOR_PREFIX outside the adapter was not caught; " +
                "the rule cannot fail, so it is not a rule. Offenders: " +
                offenders.joinToString { it.name },
        )
    }

    @Test
    fun `the rule catches a fully qualified use behind a URL`() {
        // A URL carries a double slash. A rule that removed comments with a
        // regular expression would read it as the start of a comment, drop the
        // rest of the line, and never see the use that follows it on the next
        // line.
        val offenders =
            fixtureFiles().filter { file ->
                val references = vendorReferences(file)
                references.isNotEmpty() && isOffender(file.declaredPackage(), references)
            }

        assertTrue(
            offenders.any { file -> file.name.removeSuffix(".kt") == "FullyQualifiedVendorUseAfterUrlFixture" },
            "the fixture that names the library behind a URL was not caught; the rule removes " +
                "comments with a regular expression, and a double slash inside a URL truncates " +
                "the line before the use that follows it",
        )
    }

    @Test
    fun `the rule catches a fully qualified use outside the adapter`() {
        // The other door in: a fully qualified use needs no import, and a rule that
        // watched only the import list would let it through.
        val offenders =
            fixtureFiles().filter { file ->
                val references = vendorReferences(file)
                references.isNotEmpty() && isOffender(file.declaredPackage(), references)
            }

        assertTrue(
            offenders.any { file -> file.name.removeSuffix(".kt") == "FullyQualifiedVendorUseFixture" },
            "the fixture that names the library in full was not caught; the rule watches " +
                "imports only, and a fully qualified use needs no import",
        )
    }

    @Test
    fun `the rule catches a fully qualified use that spans a line break`() {
        // The third door in: Kotlin lets a qualified name span lines, and a rule
        // that looked for the package as one contiguous string would read this
        // file as one that names nothing.
        val offenders =
            fixtureFiles().filter { file ->
                val references = vendorReferences(file)
                references.isNotEmpty() && isOffender(file.declaredPackage(), references)
            }

        assertTrue(
            offenders.any { file -> file.name.removeSuffix(".kt") == "QualifiedVendorUseAcrossLinesFixture" },
            "the fixture that names the library across a line break was not caught; the rule looks " +
                "for the package as one contiguous string, and Kotlin lets a qualified name span lines",
        )
    }

    @Test
    fun `the rule catches a fully qualified use inside a string template`() {
        // The code inside `${ }` is code. A comment in it may hold a brace, and a
        // scanner that read that brace as the end of the interpolation would drop
        // the name that follows it.
        val offenders =
            fixtureFiles().filter { file ->
                val references = vendorReferences(file)
                references.isNotEmpty() && isOffender(file.declaredPackage(), references)
            }

        assertTrue(
            offenders.any { file -> file.name.removeSuffix(".kt") == "QualifiedVendorUseInTemplateFixture" },
            "the fixture that names the library inside a string template was not caught; the " +
                "scanner reads the code in a template as string content, and a brace in a comment " +
                "ends the interpolation early",
        )
    }

    @Test
    fun `the rule catches a fully qualified use after a nested string`() {
        // The expression in a template may hold a string of its own. A scanner
        // that closed that string into the code would read the outer quote as a
        // new string, and everything after it would be text.
        val offenders =
            fixtureFiles().filter { file ->
                val references = vendorReferences(file)
                references.isNotEmpty() && isOffender(file.declaredPackage(), references)
            }

        assertTrue(
            offenders.any { file -> file.name.removeSuffix(".kt") == "QualifiedVendorUseAfterNestedStringFixture" },
            "the fixture that names the library after a nested string was not caught; the scanner " +
                "closes a string inside a template into the code, and the rest of the line becomes text",
        )
    }

    @Test
    fun `the rule catches a fully qualified use after a comment inside a template`() {
        // A comment inside a template's expression may hold a brace, and that
        // brace is not the end of the interpolation. A scanner that read it as one
        // would leave the rest of the line in the string — and the use with it.
        val offenders =
            fixtureFiles().filter { file ->
                val references = vendorReferences(file)
                references.isNotEmpty() && isOffender(file.declaredPackage(), references)
            }

        assertTrue(
            offenders.any { file ->
                file.name.removeSuffix(".kt") == "QualifiedVendorUseAfterTemplateBlockCommentFixture"
            },
            "the fixture that names the library after a comment inside a template was not caught; " +
                "the scanner reads a brace in a comment as the end of the interpolation, and the " +
                "rest of the line becomes text",
        )
    }

    @Test
    fun `the rule catches a fully qualified use through an escaped package segment`() {
        // Kotlin lets an identifier be written in backticks, and a package
        // segment is an identifier. The escaped spelling names the same package,
        // and a rule that compared the spelling would let it through.
        val offenders =
            fixtureFiles().filter { file ->
                val references = vendorReferences(file)
                references.isNotEmpty() && isOffender(file.declaredPackage(), references)
            }

        assertTrue(
            offenders.any { file ->
                file.name.removeSuffix(".kt") == "QualifiedVendorUseWithEscapedSegmentFixture"
            },
            "the fixture that names the library through an escaped package segment was not " +
                "caught; the rule compares the spelling of the package, and Kotlin lets an " +
                "identifier be written in backticks",
        )
    }

    @Test
    fun `the rule catches a fully qualified use after a nested raw string`() {
        val offenders =
            fixtureFiles().filter { file ->
                val references = vendorReferences(file)
                references.isNotEmpty() && isOffender(file.declaredPackage(), references)
            }

        assertTrue(
            offenders.any { file -> file.name.removeSuffix(".kt") == "QualifiedVendorUseAfterNestedRawStringFixture" },
            "the fixture that names the library after a nested raw string was not caught; the " +
                "scanner closes a raw string inside a template into the code, and the rest of the " +
                "line becomes text",
        )
    }

    @Test
    fun `a file that declares the adapter package is not an offender`() {
        val inside =
            fixtureFiles().filter { file ->
                val pkg = file.declaredPackage()
                pkg == ADAPTER_PACKAGE || pkg.startsWith("$ADAPTER_PACKAGE.")
            }

        assertTrue(inside.isNotEmpty(), "the fixture that declares the adapter package was not found")
        assertTrue(
            inside.none { file -> isOffender(file.declaredPackage(), vendorReferences(file)) },
            "a file that declares the adapter package was called an offender; the rule would " +
                "fail the build over the one place that is allowed to name the library",
        )
    }

    @Test
    fun `no production file reaches for the session's state`() {
        val offenders =
            productionFiles().filter { file ->
                mentionsStateSeam(file) && !isAdapterPackage(file.declaredPackage())
            }

        assertEquals(
            emptyList(),
            offenders.map { file -> file.path },
            "these production files reach for the session's state — the document behind the " +
                "session's back, and the baseline that means nothing any more. The state is " +
                "the adapter's, and the session is how a caller asks for it.",
        )
    }

    @Test
    fun `the session keeps the library's state to itself`() {
        // The rule above is about the files; this is about the class. A session that
        // handed its state out — as a property, under any name — would let a feature
        // write to the document without the session knowing.
        val sessionClass = EditorSession::class.java
        val exposedFields =
            sessionClass.declaredFields.filter { field ->
                !Modifier.isPrivate(field.modifiers) && RichTextState::class.java.isAssignableFrom(field.type)
            }
        val exposedMethods =
            sessionClass.declaredMethods.filter { method ->
                RichTextState::class.java.isAssignableFrom(method.returnType)
            }
        val openConstructors =
            sessionClass.declaredConstructors.filter { constructor ->
                // Kotlin generates a synthetic constructor carrying the
                // DefaultConstructorMarker for a value-class parameter. It is not
                // callable from Kotlin, and it takes the state as well, so it opens
                // no door that the private one does not.
                !constructor.isSynthetic &&
                    !Modifier.isPrivate(constructor.modifiers) &&
                    constructor.parameterTypes.any { RichTextState::class.java.isAssignableFrom(it) }
            }

        assertTrue(
            exposedFields.isEmpty() && exposedMethods.isEmpty() && openConstructors.isEmpty(),
            "the session hands the library's state out: " +
                (
                    exposedFields.map { it.name } +
                        exposedMethods.map { it.name } +
                        openConstructors.map { "constructor" }
                ).joinToString(),
        )
    }

    @Test
    fun `the rule catches a file that reaches for the session's state`() {
        // The positive control for the second rule: the fixture that takes the
        // document straight from the session has to be caught, or the rule is not
        // a rule.
        val offenders =
            fixtureFiles().filter { file ->
                mentionsStateSeam(file) && !isAdapterPackage(file.declaredPackage())
            }

        assertTrue(
            offenders.any { file -> file.name.removeSuffix(".kt") == "StateSeamOutsideAdapterFixture" },
            "the fixture that reaches for the session's state was not caught; the rule watches " +
                "the library's type and not the session's own property, so a feature could " +
                "write to the document behind the session's back",
        )
    }

    @Test
    fun `the state rule is not vacuous`() {
        // The rule above has to have something to find, or it measures nothing.
        val adapterFiles =
            productionFiles().filter { file -> isAdapterPackage(file.declaredPackage()) }

        assertTrue(
            adapterFiles.any { file -> mentionsStateSeam(file) },
            "no file in `$ADAPTER_PACKAGE names the session's state any more, so the state rule " +
                "is not measuring the boundary it claims to hold",
        )
    }

    /**
     * Whether a file that names the library is outside the adapter.
     *
     * A pure function of the package and the references, so that the positive
     * control can run it over a file that does not exist: a rule that has never been
     * seen to fire is a rule that has stopped working.
     */
    private fun isOffender(
        packageName: String,
        references: List<String>,
    ): Boolean = references.isNotEmpty() && !isAdapterPackage(packageName)

    /** Whether a package is the adapter's own — the package, or a package under it. */
    private fun isAdapterPackage(packageName: String): Boolean =
        packageName == ADAPTER_PACKAGE || packageName.startsWith("$ADAPTER_PACKAGE.")

    /**
     * The name as the compiler reads it.
     *
     * Kotlin lets an identifier be written in backticks, and a package segment is
     * an identifier: `com.`mohamedrejeb`.richeditor` names the same package as
     * `com.mohamedrejeb.richeditor`. A rule that compared the spelling would read
     * the escaped one as a different package — and let it through.
     */
    private fun String.withoutBackticks(): String = replace("`", "")

    /**
     * The references to the editor library in one file: its imports, and any fully
     * qualified use in the code.
     *
     * The imports are what a file normally uses. The fully qualified use is the
     * other way in — `com.mohamedrejeb.richeditor.model.RichTextState()` needs no
     * import at all — and a rule that watched only the import list would miss it.
     * Such a name may span lines, so it is matched segment by segment.
     * Comments are stripped, so prose about the library in a KDoc is not a
     * reference.
     */
    private fun vendorReferences(file: KoFileDeclaration): List<String> {
        val imports = file.imports.map { it.name }.filter { it.withoutBackticks().startsWith(VENDOR_PREFIX) }
        val body = file.scannedCode()
        val namesTheLibrary = VENDOR_QUALIFIED_NAME.containsMatchIn(body)
        val qualified = if (namesTheLibrary) listOf("$VENDOR_PREFIX (fully qualified)") else emptyList()
        return imports + qualified
    }

    /**
     * Whether a file reaches for the session's state by name.
     *
     * The state is private in `EditorSession`, so no production file can name it in
     * code that compiles — but a file that tried to would have to be written first,
     * and the write is what the gate has to stop. The name is distinctive on
     * purpose: it says what it is.
     */
    private fun mentionsStateSeam(file: KoFileDeclaration): Boolean =
        Regex("""\b$STATE_SEAM\b""").containsMatchIn(file.scannedCode())

    /**
     * The code of a file: no comments, no string literals.
     *
     * Prose is not a reference — a KDoc that names the library is not a use of
     * it — and neither is a piece of text: a URL in a string is not a use of it
     * either. The removal is done by a scanner that knows the language, because
     * a double slash inside a URL looks like a comment to a regular expression,
     * and the line it swallows takes the next line's fully qualified use with
     * it.
     */
    private fun KoFileDeclaration.scannedCode(): String =
        KotlinSourceScanner.codeOnly(
            text
                .lineSequence()
                .filterNot { it.trimStart().startsWith("import ") }
                .joinToString("\n"),
        )

    /**
     * The package a file declares.
     *
     * The declaration, not the path: a file whose path does not mirror its package
     * is still in the package it declares.
     */
    private fun KoFileDeclaration.declaredPackage(): String = packagee?.name.orEmpty()

    /**
     * Every production file that can name the editor library.
     *
     * The commonMain roots come from the shared Konsist scope; the platform roots
     * and `:desktopApp` come from the build, which declares them. Both are read: a
     * gate that walks one tree says nothing about the other.
     */
    private fun productionFiles(): List<KoFileDeclaration> =
        (CommonMainKonsistScope.scope.files + platformScope().files).distinctBy { it.path }

    /**
     * The platform and app-shell production roots, as the build declares them.
     *
     * The scopes are built once: a scope is a parse of a tree, and the tree
     * cannot change while the run is going — the same reason
     * `CommonMainKonsistScope` keeps one scope for the whole JVM.
     */
    private val platformScopes: List<Pair<String, KoScope>> by lazy {
        val roots =
            System
                .getProperty("platformProductionRoots")
                ?.split(File.pathSeparator)
                ?.filter { it.isNotBlank() }
                ?: error(
                    "platformProductionRoots system property is not set — " +
                        "see the jvmTest task config in shared/build.gradle.kts",
                )
        check(roots.isNotEmpty()) { "platformProductionRoots is empty — the scan would read nothing" }
        roots.map { root -> root to Konsist.scopeFromExternalDirectory(root) }
    }

    /** The platform and app-shell production roots, as one scope. */
    private fun platformScope(): KoScope = platformScopes.map { it.second }.reduce { all, next -> all + next }

    /**
     * The root of the checkout.
     *
     * From the root the build declares for `:shared`'s commonMain — the path says
     * where the checkout is. The working directory is no answer: the build moves
     * it to the allure directory before the tests run.
     */
    private fun repoRoot(): File {
        val commonMain =
            File(
                System.getProperty("commonMain.root")
                    ?: error(
                        "commonMain.root system property is not set — " +
                            "see the jvmTest task config in shared/build.gradle.kts",
                    ),
            )
        // <repo>/shared/src/commonMain/kotlin -> <repo>
        return generateSequence(commonMain.parentFile) { it.parentFile }
            .drop(3)
            .firstOrNull()
            ?: error("commonMain.root is `$commonMain, which is not inside a checkout")
    }

    /**
     * The fixture files the positive control reads.
     *
     * They live outside the Kotlin source path, so they never compile, and their
     * paths do not mirror their packages, so the rule is exercised on the very thing
     * it has to get right.
     */
    private fun fixtureFiles(): List<KoFileDeclaration> {
        val root =
            System.getProperty("jvmTestFixtures.root")
                ?: error(
                    "jvmTestFixtures.root system property is not set — " +
                        "see the jvmTest task config in shared/build.gradle.kts",
                )
        return Konsist.scopeFromExternalDirectory(root).files.toList()
    }

    private companion object {
        /** The vendor package. Everything the rule looks for starts with it. */
        const val VENDOR_PREFIX = "com.mohamedrejeb.richeditor"

        /**
         * The vendor package as it is written in code — spelled out, with the line
         * breaks a qualified expression may carry.
         *
         * Kotlin lets a qualified name span lines: the dot may sit on the next
         * line, and the name before it may end there too. A rule that looked for
         * the prefix as one contiguous string would read
         *
         *     val state: com.mohamedrejeb
         *         .richeditor.model.RichTextState()
         *
         * as a file that names nothing — and the use would walk through the gate.
         * So the segments are matched one by one, with whitespace (a line break
         * included) allowed around the dots, and a segment may be written in
         * backticks — Kotlin allows it, and `com.`mohamedrejeb`.richeditor` is the
         * same package as `com.mohamedrejeb.richeditor`.
         */
        val VENDOR_QUALIFIED_NAME =
            Regex("""\bcom\s*\.\s*`?mohamedrejeb`?\s*\.\s*`?richeditor`?\b""")

        /** The one package that may name the library. */
        const val ADAPTER_PACKAGE = "com.singularity.todo.core.ui.rich"

        /** The name of the session's state — the seam the second rule watches. */
        const val STATE_SEAM = "richTextState"

        /**
         * The production roots that can name the editor library.
         *
         * Named here, and not read from the property the build hands over: a root
         * dropped from that property would take the expectation with it, and the
         * control would watch nothing. `:shared`'s own source sets see the
         * library — it is an `implementation` dependency of the module — and
         * `:desktopApp` declares it for its tests, so its production sources are
         * scanned as well.
         */
        val EXPECTED_PRODUCTION_ROOTS =
            listOf(
                "shared/src/commonMain/kotlin",
                "shared/src/androidMain/kotlin",
                "shared/src/jvmMain/kotlin",
                "shared/src/jvmAndroidMain/kotlin",
                "desktopApp/src/main/kotlin",
            )
    }
}
