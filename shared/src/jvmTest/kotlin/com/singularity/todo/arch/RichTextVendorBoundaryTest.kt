package com.singularity.todo.arch

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.container.KoScope
import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import com.mohamedrejeb.richeditor.model.RichTextState
import com.singularity.todo.core.ui.rich.EditorSession
import org.junit.jupiter.api.Tag
import java.io.File
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The rich-text engine is named by the adapter layer, and by nothing else.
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
 * The adapter is two packages, and the split is by what a caller needs:
 *
 * - `core/richtext` — the engine's own conversions. `RichTextCodec` owns the
 *   library's serialiser, and a **domain** may ask it for a projection: the
 *   Notes domain converts a body between Markdown and HTML without importing a
 *   **UI** package to do it. A conversion is not a screen's business.
 * - `core/ui/rich` — the Compose adapter. `EditorSession` owns the library's
 *   state, `RichTextSurfaces` owns its composables, `EditorToolbar` owns the
 *   formatting vocabulary. A screen asks it for a session and for a surface.
 *
 * A feature asks the adapter for HTML, for Markdown, for a session and for a
 * surface — and never learns what the library calls any of them.
 *
 * ## The four rules
 *
 * **One: only the adapter names the library.** A production file outside
 * the adapter packages that imports `com.mohamedrejeb.richeditor.*` — or names a
 * type of it in full — is an offender.
 *
 * **Two: only the adapter reaches for the session's state.** The session keeps the
 * library's state private, and the gate checks that it stays that way: no
 * production file outside the adapter may name the state, and the session itself
 * may not hand it out through any member. Without the second rule, the first one
 * would be a half-measure: a session that exposed its state under any other name
 * would let a feature write to the document behind the session's back.
 *
 * **Three: the domain does not depend on the rich-text UI.** A production file in
 * a `domain` or a `data` package may not reach `core/ui/rich` — neither by an
 * import nor by a fully qualified name. The first rule
 * holds the *library* out of the domain; this one holds the **UI** out of it. The
 * dependency that started this: the Notes domain imported a UI package for a
 * serialiser, so a decision about the editor's screen reached into the model. The
 * model does not get to depend on the screens — and the rule is executable, so
 * the next import of that shape fails the build instead of waiting for a review.
 *
 * **Four: the engine does not depend on the UI.** `core/richtext` is *below*
 * `core/ui/rich`, and "below" has to mean something: a file in the engine's
 * package may not reach the UI package. The third rule says the model stays out
 * of the screens; this one says the screens stay out of the engine, so the two
 * packages cannot drift into a cycle. A conversion that needs the toolbar's
 * vocabulary would have to move down into the engine instead — and the engine
 * must not reach up for it.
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
 * ## How the names are read
 *
 * The rule reads the **syntax tree**, not the text. The compiler's own parser is
 * already on the test classpath (`KotlinPsi`), and it answers the question the
 * compiler asks: a string is a string, a comment is a comment, and a qualified
 * name is a qualified name — however it is spelled, with backticks or with the
 * dot on the next line, and whatever it hides behind. A rule that read the text
 * would have to strip the prose itself, and a scanner that strips it with a
 * regular expression loses the use that follows a URL: a double slash inside a
 * URL looks like the start of a comment. The fixtures below are the doors such a
 * rule walks through, and the gate has to close every one of them.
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
    fun `only the adapter packages name the editor library`() {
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
            "these production files name `$VENDOR_PREFIX outside the adapter packages " +
                "$ADAPTER_PACKAGES. The library's state, its history and its serialiser are " +
                "the adapter's business: use EditorSession, RichTextCodec and " +
                "RichTextContent instead of RichTextState, and let the adapter convert. " +
                "Offenders:\n" + offenders.joinToString("\n") { "  - $it" },
        )
    }

    @Test
    fun `the adapter packages still name the editor library`() {
        // Without this, emptying the adapter would make the rule above vacuously
        // true: no file would be an offender because nothing would import anything.
        val adapterFiles = productionFiles().filter { file -> isAdapterPackage(file.declaredPackage()) }

        assertTrue(adapterFiles.isNotEmpty(), "no file in $ADAPTER_PACKAGES was found in the scan")
        assertTrue(
            adapterFiles.any { file -> vendorReferences(file).isNotEmpty() },
            "no file in $ADAPTER_PACKAGES names `$VENDOR_PREFIX any more, so the adapter is " +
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
            files.any { file -> isAdapterPackage(file.declaredPackage()) },
            "the adapter packages were not found in the scan",
        )
        assertTrue(
            files.any { file -> !isAdapterPackage(file.declaredPackage()) },
            "the scan read the adapter and nothing else",
        )
    }

    @Test
    fun `the scan reads every production root that can name the library`() {
        // A scan over less code reports green exactly like a scan over all of it.
        //
        // The roots are **derived**, not listed: the modules that declare the
        // editor library are read out of the build files, and their production
        // source sets are read out of the checkout. A list written down here
        // would have been a list that could be edited down together with the
        // build's list, and the gate would report green about less code than the
        // repository has. Derived, the two lists cannot agree on leaving a root
        // out: a root that is not scanned is a root that is missing from the
        // scan, and a source set that appears on disk is a root the gate has to
        // read before it can say anything about the boundary.
        //
        // The comparison is an equality, not a containment. Containment lets a
        // root out of the scan while the expectation keeps it; equality fails
        // on both directions — a root that is not scanned, and a root that is
        // scanned but is not expected.
        val scanned = productionFiles().map { file -> file.path }
        val root = repoRoot()
        val expected = expectedProductionRoots()
        // The scope also reads the other modules' commonMain roots — `:mvi`,
        // `:core-domain`, `:core-database` — which cannot name the library at all.
        // Only the modules that declare it are compared here.
        val modules = declaringModules()
        val read = scannedRoots().filter { path -> modules.any { module -> path.startsWith(module + "/") } }

        assertTrue(
            expected.isNotEmpty(),
            "no production root that can name the library was found — the modules that " +
                "declare it are read out of the build files, and nothing was found",
        )

        val notScanned = expected - read
        val scannedByMistake = read - expected

        assertTrue(
            notScanned.isEmpty() && scannedByMistake.isEmpty(),
            "the roots the gate reads are not the roots that can name the library. A root " +
                "that is not scanned reports green about less code than the repository has, " +
                "and a root that is scanned but not expected is a root the gate does not " +
                "know about. Not scanned: ${notScanned.sorted()}. " +
                "Scanned by mistake: ${scannedByMistake.sorted()}",
        )

        expected.forEach { relative ->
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
        // A URL carries a double slash. A rule that read the text and removed
        // comments with a regular expression would read it as the start of a
        // comment, drop the rest of the line, and never see the use that follows
        // it on the next line.
        val offenders =
            fixtureFiles().filter { file ->
                val references = vendorReferences(file)
                references.isNotEmpty() && isOffender(file.declaredPackage(), references)
            }

        assertTrue(
            offenders.any { file -> file.name.removeSuffix(".kt") == "FullyQualifiedVendorUseAfterUrlFixture" },
            "the fixture that names the library behind a URL was not caught; the rule reads the " +
                "syntax tree, and a URL in a string must not hide the use that follows it",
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
    fun `the rule catches an aliased import outside the adapter`() {
        // An alias renames the import, not the package: `import ... as VendorState`
        // reaches for the library all the same. A rule that read the import list
        // but skipped the aliased entries would let the library through under a
        // short name.
        val offenders =
            fixtureFiles().filter { file ->
                val references = vendorReferences(file)
                references.isNotEmpty() && isOffender(file.declaredPackage(), references)
            }

        assertTrue(
            offenders.any { file -> file.name.removeSuffix(".kt") == "AliasVendorImportOutsideAdapterFixture" },
            "the fixture that imports `$VENDOR_PREFIX behind an alias was not caught; the rule " +
                "reads the import list but not the aliased entries, and the library walks " +
                "through the gate under a short name",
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
        // rule that read that brace as the end of the interpolation would drop
        // the name that follows it.
        val offenders =
            fixtureFiles().filter { file ->
                val references = vendorReferences(file)
                references.isNotEmpty() && isOffender(file.declaredPackage(), references)
            }

        assertTrue(
            offenders.any { file -> file.name.removeSuffix(".kt") == "QualifiedVendorUseInTemplateFixture" },
            "the fixture that names the library inside a string template was not caught; the rule " +
                "reads the syntax tree, and the code inside a template is code",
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
            "the fixture that names the library after a nested string was not caught; the rule reads " +
                "the syntax tree, and a string inside a template must not close the interpolation",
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
                "the rule reads the syntax tree, and a brace in a comment must not end the " +
                "interpolation",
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
            "the fixture that names the library after a nested raw string was not caught; the rule " +
                "reads the syntax tree, and a raw string inside a template must not close the " +
                "interpolation",
        )
    }

    @Test
    fun `a file that declares the adapter package is not an offender`() {
        val inside = fixtureFiles().filter { file -> isAdapterPackage(file.declaredPackage()) }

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
            "no file in $ADAPTER_PACKAGES names the session's state any more, so the state rule " +
                "is not measuring the boundary it claims to hold",
        )
    }

    @Test
    fun `the domain does not depend on the rich-text ui`() {
        val offenders =
            productionFiles().filter { file ->
                isDomainOrData(file.declaredPackage()) && reachesRichTextUi(file)
            }

        assertEquals(
            emptyList(),
            offenders.map { file -> file.path },
            "these files in a domain or a data package import the rich-text UI. The model " +
                "does not depend on the screens: a conversion is asked of `core/richtext`, " +
                "and a session belongs to a screen. Offenders:\n" +
                offenders.joinToString("\n") { "  - ${it.path}" },
        )
    }

    @Test
    fun `the rule catches a domain that imports the rich-text ui`() {
        // The positive control for the third rule: the fixture that imports the UI
        // adapter from a domain package has to be caught, or the rule is not a rule.
        val offenders =
            fixtureFiles().filter { file ->
                isDomainOrData(file.declaredPackage()) && reachesRichTextUi(file)
            }

        assertTrue(
            offenders.any { file -> file.name.removeSuffix(".kt") == "RichTextUiImportedByDomainFixture" },
            "the fixture that imports the rich-text UI from a domain package was not caught; " +
                "the rule has to see the import in the package that carries the layer",
        )
    }

    @Test
    fun `the rule catches a domain that imports the rich-text ui behind an alias`() {
        // The same second door as the plain import, with an alias on it: the
        // alias names the same package, so a model that reaches for the screens
        // under a short name reaches for the screens all the same.
        val offenders =
            fixtureFiles().filter { file ->
                isDomainOrData(file.declaredPackage()) && reachesRichTextUi(file)
            }

        assertTrue(
            offenders.any { file -> file.name.removeSuffix(".kt") == "AliasRichTextUiImportedByDomainFixture" },
            "the fixture that imports the rich-text UI behind an alias was not caught; the rule " +
                "has to see an aliased import, not only a plain one",
        )
    }

    @Test
    fun `the ui rule is not vacuous`() {
        // The rule above has to have something to find, or it measures nothing: the
        // screens do import the adapter, and the domain does not.
        val screens = productionFiles().filter { file -> reachesRichTextUi(file) }

        assertTrue(
            screens.isNotEmpty(),
            "no production file imports the rich-text UI any more, so the rule is not " +
                "measuring the boundary it claims to hold",
        )
        assertTrue(
            screens.none { file -> isDomainOrData(file.declaredPackage()) },
            "a domain or data file imports the rich-text UI: ${screens.map { it.path }}",
        )
    }

    @Test
    fun `the engine does not depend on the rich-text ui`() {
        // The engine is *below* the UI. "Below" is a claim about the direction of
        // the dependency, and a claim that no rule holds is a claim in prose only.
        val offenders =
            productionFiles().filter { file ->
                isEnginePackage(file.declaredPackage()) && reachesRichTextUi(file)
            }

        assertEquals(
            emptyList(),
            offenders.map { file -> file.path },
            "these files in the engine's package reach the rich-text UI. The engine is below " +
                "the UI: the session, the surfaces and the toolbar belong to a screen, and a " +
                "conversion that needs them has to move down into the engine instead. " +
                "Offenders:\n" + offenders.joinToString("\n") { "  - ${it.path}" },
        )
    }

    @Test
    fun `the rule catches an engine that reaches the rich-text ui`() {
        // The positive control for the fourth rule.
        val offenders =
            fixtureFiles().filter { file ->
                isEnginePackage(file.declaredPackage()) && reachesRichTextUi(file)
            }

        assertTrue(
            offenders.any { file -> file.name.removeSuffix(".kt") == "RichTextUiImportedByEngineFixture" },
            "the fixture that reaches the rich-text UI from the engine's package was not " +
                "caught; the rule has to see the import in the package that carries the layer",
        )
    }

    @Test
    fun `the rule catches a domain that reaches the rich-text ui by a qualified name`() {
        // The import list is not the only way in. A fully qualified use needs no
        // import at all, and a rule that watched only the imports would let it
        // through — the same second door the vendor rule has to watch.
        val offenders =
            fixtureFiles().filter { file ->
                isDomainOrData(file.declaredPackage()) && reachesRichTextUi(file)
            }

        assertTrue(
            offenders.any {
                it.name.removeSuffix(".kt") == "RichTextUiUsedByQualifiedNameInDomainFixture"
            },
            "the fixture that reaches the rich-text UI by a fully qualified name was not " +
                "caught; the rule has to see a qualified use, not only an import",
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

    /** Whether a package is one of the adapter's own — the package, or a package under it. */
    private fun isAdapterPackage(packageName: String): Boolean =
        ADAPTER_PACKAGES.any { adapter ->
            packageName == adapter || packageName.startsWith("$adapter.")
        }

    /**
     * Whether a package belongs to a layer that must not depend on the screens.
     *
     * The layers are named by the package path the repository already uses:
     * `feature/<name>/domain` holds the model and the logic, `feature/<name>/data`
     * holds the persistence. Neither of them may reach up into `core/ui`.
     */
    private fun isDomainOrData(packageName: String): Boolean =
        packageName.split('.').any { segment -> segment == "domain" || segment == "data" }

    /**
     * Whether a file reaches the rich-text UI adapter.
     *
     * Two doors: the import list, which is what a file normally uses, and the
     * fully qualified use, which needs no import at all. The rule is about the
     * *package*, not about the library — but a package is reachable by both
     * doors, and a rule that watched only one of them would let the other
     * through.
     */
    private fun reachesRichTextUi(file: KoFileDeclaration): Boolean {
        val references = references(file)

        return references.imports.namesPackage(RICH_TEXT_UI_PACKAGE) ||
            references.qualifiedNames.namesPackage(RICH_TEXT_UI_PACKAGE)
    }

    /**
     * Whether a package belongs to the rich-text engine — the package the
     * conversions live in, and the one that sits below the UI.
     */
    private fun isEnginePackage(packageName: String): Boolean =
        packageName == ENGINE_PACKAGE || packageName.startsWith("$ENGINE_PACKAGE.")

    /**
     * The references to the editor library in one file: its imports, and any fully
     * qualified use in the code.
     *
     * The imports are what a file normally uses. The fully qualified use is the
     * other way in — `com.mohamedrejeb.richeditor.model.RichTextState()` needs no
     * import at all — and a rule that watched only the import list would miss it.
     * Both are read from the syntax tree, so a name that spans lines, a name that
     * is written in backticks and a name that hides behind a URL are all names.
     */
    private fun vendorReferences(file: KoFileDeclaration): List<String> {
        val references = references(file)

        return references.imports.filter { name -> name.startsWith(VENDOR_PREFIX) } +
            references.qualifiedNames.filter { name -> name.startsWith(VENDOR_PREFIX) }
    }

    /**
     * Whether a file reaches for the session's state by name.
     *
     * The state is private in `EditorSession`, so no production file can name it in
     * code that compiles — but a file that tried to would have to be written first,
     * and the write is what the gate has to stop. The name is distinctive on
     * purpose: it says what it is.
     */
    private fun mentionsStateSeam(file: KoFileDeclaration): Boolean = references(file).identifiers.contains(STATE_SEAM)

    /**
     * The names a file uses, read from the syntax tree.
     *
     * The tree is parsed once per file and kept: the gate asks the same file the
     * same questions from a dozen tests, and a parse of the whole tree is not
     * free. The cache is shared by the whole class — the tests of one class share
     * a JVM, and a file's names do not change while the run is going.
     */
    private fun references(file: KoFileDeclaration): References =
        referencesByPath.computeIfAbsent(file.path) {
            KotlinReferences.of(file.text, file.name)
        }

    /**
     * Whether any of the names belongs to a package.
     *
     * The names are read the way the compiler reads them, so a package segment
     * written in backticks and a name broken across lines are the package they
     * name.
     */
    private fun List<String>.namesPackage(packageName: String): Boolean =
        any { name -> name == packageName || name.startsWith("$packageName.") }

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
     * The production roots the gate reads, as paths relative to the checkout.
     *
     * The commonMain roots come from the shared Konsist scope and the platform
     * roots from the build; both are read, because a gate that walks one tree says
     * nothing about the other.
     */
    private fun scannedRoots(): Set<String> {
        val root = repoRoot()
        val roots =
            CommonMainKonsistScope.roots + platformScopes.map { it.first }

        return roots
            .map { path ->
                root
                    .toPath()
                    .relativize(File(path).toPath())
                    .toString()
                    .replace('\\', '/')
            }.toSet()
    }

    /**
     * The production roots that can name the editor library, derived from the
     * checkout.
     *
     * The library is reachable from a module's production sources only where the
     * module declares it. So the roots are: the modules whose build file names the
     * library, and every production source set those modules have.
     *
     * Derived, not written down: a list in this file would be a list that could be
     * edited down together with the build's list, and the gate would report green
     * about less code than the repository has. A source set that appears on disk —
     * a new `nativeMain`, a new `androidMain` — is a root the gate has to read
     * before it can say anything about the boundary, and the derivation says so
     * without anybody remembering to add it to a list.
     */
    private fun expectedProductionRoots(): Set<String> {
        val root = repoRoot()

        return modulesThatDeclareTheLibrary(root)
            .flatMap { module -> productionSourceRoots(module) }
            .map { path ->
                root
                    .toPath()
                    .relativize(path.toPath())
                    .toString()
                    .replace('\\', '/')
            }.toSet()
    }

    /**
     * The modules that declare the editor library, as paths relative to the
     * checkout — `shared`, `desktopApp`.
     */
    private fun declaringModules(): Set<String> {
        val root = repoRoot()

        return modulesThatDeclareTheLibrary(root)
            .map { module ->
                root
                    .toPath()
                    .relativize(module.toPath())
                    .toString()
                    .replace('\\', '/')
            }.toSet()
    }

    /**
     * The modules whose build file declares the editor library.
     *
     * Read out of the build files rather than written down: a module that gains
     * the dependency gains a gate obligation with it, and the obligation is not
     * something a human has to remember.
     */
    private fun modulesThatDeclareTheLibrary(root: File): List<File> =
        root
            .walkTopDown()
            .maxDepth(3)
            .filter { file -> file.isFile && file.name == "build.gradle.kts" }
            .filter { file -> file.readText().contains(LIBRARY_DEPENDENCY) }
            .map { file -> file.parentFile }
            .toList()

    /**
     * The production source sets of a module: the `src/<set>/kotlin` directories
     * that hold Kotlin files, and that are not a test source set.
     *
     * A test source set is exempt by name — `commonTest`, `jvmTest`,
     * `androidHostTest` — because a test may name the library: a test of the
     * adapter's behaviour has to reach the document the way a keystroke does.
     */
    private fun productionSourceRoots(module: File): List<File> {
        val sources = File(module, "src")
        if (!sources.isDirectory) return emptyList()

        return sources
            .listFiles()
            .orEmpty()
            .filter { set -> set.isDirectory && !set.name.endsWith("Test") }
            .map { set -> File(set, "kotlin") }
            .filter { root -> root.isDirectory && root.walkTopDown().any { it.extension == "kt" } }
    }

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
        /**
         * The names every file uses, by path.
         *
         * The gate asks the same file the same questions from a dozen tests, and
         * the tree is parsed once per file: the parse is the expensive part, and
         * the names of a file do not change while the run is going.
         */
        private val referencesByPath = ConcurrentHashMap<String, References>()

        /** The vendor package. Everything the rule looks for starts with it. */
        const val VENDOR_PREFIX = "com.mohamedrejeb.richeditor"

        /**
         * The packages that make up the rich-text adapter, and the only ones that
         * may name the library.
         *
         * Two of them, and the split is by what a caller needs. `core/richtext`
         * holds the engine's own conversions — a **domain** may ask it for a
         * projection, because a conversion is not a screen's business.
         * `core/ui/rich` holds the Compose adapter — a session, a surface and the
         * formatting vocabulary, which belong to a screen.
         */
        val ADAPTER_PACKAGES =
            listOf(
                "com.singularity.todo.core.richtext",
                "com.singularity.todo.core.ui.rich",
            )

        /** The rich-text UI adapter — the package a screen may use and a domain may not. */
        const val RICH_TEXT_UI_PACKAGE = "com.singularity.todo.core.ui.rich"

        /** The rich-text engine — the package below the UI, where the conversions live. */
        const val ENGINE_PACKAGE = "com.singularity.todo.core.richtext"

        /**
         * The library's coordinate in the build files.
         *
         * The gate reads the build files to find the modules that declare the
         * library: a module that declares it gains a gate obligation, and the
         * obligation is not something a human has to remember.
         */
        const val LIBRARY_DEPENDENCY = "rich.editor.compose"

        /** The name of the session's state — the seam the second rule watches. */
        const val STATE_SEAM = "richTextState"
    }
}
