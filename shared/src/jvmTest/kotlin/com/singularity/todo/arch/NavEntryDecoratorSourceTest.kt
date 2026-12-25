package com.singularity.todo.arch

import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The ViewModel-store decorator has one source, and the outer path's decorator
 * order is the one the navigation needs.
 *
 * ## Why the order is a rule and not a preference
 *
 * The outer shell's decorator list is built in three steps:
 *
 * 1. the ViewModel-store decorator — every entry gets its own store;
 * 2. the caller-supplied decorators — in the order the caller gave them;
 * 3. the saveable-state holder — last, because the ViewModel-store decorator
 *    needs it to provide the `SavedStateHandle`.
 *
 * Reordering them is not a refactor: the saveable-state holder provides state to
 * the store, so it has to be inside the store's scope.
 *
 * ## What is pinned
 *
 * - the ViewModel-store decorator is *called* in exactly one production place —
 *   `feature/nav/NavEntryDecorators.kt`. A file that imports it is not a caller:
 *   a file may call it twice, and a file may call it without importing it at all,
 *   by naming it in full. So the gate counts the calls, in every production root;
 * - the nested path (`rememberAppEntryDecorators`) stays free of the
 *   saveable-state holder: the nested graphs do not own that responsibility, the
 *   outer shell does;
 * - the outer path keeps the order above, read from the operations it performs —
 *   not from the place its text happens to sit at.
 *
 * ## How the sources are read
 *
 * With [ProductionSources] — the commonMain roots of every production module and
 * the platform production roots — and with the compiler's own parser
 * ([KotlinReferences], [KotlinPsi]). A comment that names a function is not a
 * call to it, and a string that holds the name is not a call either; the parser
 * knows the difference.
 */
@Tag("fast")
class NavEntryDecoratorSourceTest {
    @Test
    fun `the ViewModel-store decorator is created in one production place`() {
        val calls = decoratorCalls(ProductionSources.all())

        assertEquals(
            1,
            calls.size,
            "the ViewModel-store decorator must be called in one production place, not " +
                "several — every extra call is another place for the decorator order to " +
                "drift, and a call written in full needs no import to be a call: " +
                calls.map { call -> "${call.path}: ${call.callee}" },
        )

        assertTrue(
            calls
                .single()
                .path
                .replace('\\', '/')
                .endsWith("/$DECORATOR_SOURCE"),
            "the ViewModel-store decorator belongs to $DECORATOR_SOURCE, not to " +
                "${calls.single().path}",
        )
    }

    @Test
    fun `the platform roots are read for the decorator`() {
        val platform = ProductionSources.platform()

        assertTrue(
            platform.isNotEmpty(),
            "the platform production roots must be read — a call site in `jvmMain` is " +
                "as much a second source as one in `commonMain`, and a root that is not " +
                "read is a root that is not scanned",
        )

        // The control: the platform scan is the same scan, pointed at a directory
        // of its own. A control that could only prove the shared scan would prove
        // nothing about the platform one.
        val calls = decoratorCalls(ProductionSources.platform(listOf(platformFixtureRoot())))

        assertEquals(
            1,
            calls.size,
            "the platform scan must find the call in the platform fixture — the platform " +
                "roots are read the same way the shared roots are: " +
                calls.map { call -> "${call.path}: ${call.callee}" },
        )
    }

    /**
     * The alias is resolved by the same reading that reads the platform roots.
     *
     * The control above proves that the platform roots are read; this one proves
     * that what is read there is resolved the same way: a call behind an alias in
     * a platform root is a call, and a second source.
     */
    @Test
    fun `a call behind an alias is a call in a platform root`() {
        val calls = decoratorCalls(ProductionSources.platform(listOf(platformAliasFixtureRoot())))

        assertEquals(
            1,
            calls.size,
            "the platform scan must resolve the alias too — the platform roots are read " +
                "by the same reading, and a call behind an alias is a call: " +
                calls.map { call -> "${call.path}: ${call.callee}" },
        )
    }

    @Test
    fun `the outer path orders the decorators app, caller, saveable`() {
        val operations = outerDecoratorOperations()

        val app = operations.indexOf(ADD_APP)
        val caller = operations.indexOf(ADD_CALLER)
        val saveable = operations.indexOf(ADD_SAVEABLE)

        listOf(ADD_APP to app, ADD_CALLER to caller, ADD_SAVEABLE to saveable).forEach { (marker, at) ->
            assertTrue(
                at >= 0,
                "the outer path must perform `$marker` — the decorator order cannot be " +
                    "read if the operation is gone (renaming it means updating this gate; " +
                    "that is what an order gate is for). The operations are: $operations",
            )
        }

        assertTrue(
            app < caller && caller < saveable,
            "the outer decorator order must be ViewModel store → caller decorators → " +
                "SaveableStateHolder. The saveable-state holder provides the " +
                "`SavedStateHandle` the ViewModel store needs, so it comes last; the " +
                "caller's decorators keep the order the caller gave them. The " +
                "operations are: $operations",
        )
    }

    @Test
    fun `the saveable-state holder is added once, by the outer path`() {
        val calls = callsTo(ProductionSources.all(), SAVEABLE_HOLDER)

        assertEquals(
            1,
            calls.size,
            "the saveable-state holder is the outer shell's responsibility and it is added " +
                "once: " + calls.map { call -> "${call.path}: ${call.callee}" },
        )
        assertTrue(
            calls
                .single()
                .path
                .replace('\\', '/')
                .endsWith("/feature/nav/Nav3State.kt"),
            "the saveable-state holder belongs to the outer path, not to " +
                "${calls.single().path}",
        )
    }

    @Test
    fun `the nested path adds no saveable-state holder`() {
        val nested = ProductionSources.all().filter { source -> isNestedPath(source) }

        val offenders =
            nested.flatMap { source ->
                callsTo(listOf(source), SAVEABLE_HOLDER).map { call ->
                    "${call.path}: ${call.callee}"
                }
            }

        assertEquals(
            emptyList(),
            offenders,
            "the nested graphs must not gain a saveable-state holder — that is the outer " +
                "shell's responsibility, and a nested graph that added one would give " +
                "every nested entry a second saveable scope",
        )
    }

    /**
     * The control for the counting: two calls in one file are two calls.
     *
     * A file that imports the decorator once and calls it twice has two call
     * sites, and a gate that counted the importing files would call it one.
     */
    @Test
    fun `two calls in one file are two sources`() {
        val calls = decoratorCalls(fixtureSources("decorator/TwoDecoratorCallsFixture.kt"))

        assertEquals(
            2,
            calls.size,
            "two calls in one file are two call sites — the gate counts the calls, not " +
                "the files: " + calls.map { call -> "${call.path}: ${call.callee}" },
        )
    }

    /**
     * The control for the counting: a call in another file is a second source.
     */
    @Test
    fun `a call in another production file is a second source`() {
        val calls =
            decoratorCalls(
                fixtureSources(
                    "decorator/DecoratorCallFixture.kt",
                    "decorator/SecondDecoratorCallFixture.kt",
                ),
            )

        assertEquals(
            2,
            calls.size,
            "a call in another production file is a second source — the gate counts the " +
                "calls in every production root: " +
                calls.map { call -> "${call.path}: ${call.callee}" },
        )
    }

    /**
     * The control for the counting: a call written in full is a call.
     *
     * It needs no import, so a gate that counted the imports would miss it.
     */
    @Test
    fun `a fully qualified call is a call`() {
        val calls = decoratorCalls(fixtureSources("decorator/FullyQualifiedDecoratorCallFixture.kt"))

        assertEquals(
            1,
            calls.size,
            "a call written in full is a call — the import list says nothing about it: " +
                calls.map { call -> "${call.path}: ${call.callee}" },
        )
    }

    /**
     * The control for the alias: a call behind an alias is a call.
     *
     * An import alias renames the call, not the function: the file reaches for
     * the same decorator as any other file. A gate that reads the name the call
     * is written under sees a function it does not know — and the decorator has
     * a second call site.
     */
    @Test
    fun `a call through an alias is a call`() {
        val calls = decoratorCalls(fixtureSources("decorator/AliasedDecoratorCallFixture.kt"))

        assertEquals(
            1,
            calls.size,
            "a call behind an alias is a call to the function it imports — the alias " +
                "renames the call, not the function: " +
                calls.map { call -> "${call.path}: ${call.callee}" },
        )
    }

    /**
     * The control for the alias: another function behind the same alias is not
     * a call to the decorator.
     *
     * Resolving an alias has to answer *which* function is reached for. An
     * alias that resolves to the saveable-state holder is not the ViewModel-store
     * decorator, whatever it is called.
     */
    @Test
    fun `an alias of another function is not a call to the decorator`() {
        val calls = decoratorCalls(fixtureSources("decorator/AliasedOtherFunctionFixture.kt"))

        assertEquals(
            0,
            calls.size,
            "the alias resolves to the function it imports, and this one is not the " +
                "ViewModel-store decorator: " +
                calls.map { call -> "${call.path}: ${call.callee}" },
        )
    }

    /**
     * The control for the name: another package's function of the same name is
     * not the decorator.
     *
     * The name is the decorator's name and the function is not the decorator. A
     * gate that matched the short name would report a second source of the
     * decorator where there is none.
     */
    @Test
    fun `a call to another package's function of the same name is not a call to the decorator`() {
        val calls = decoratorCalls(fixtureSources("decorator/OtherPackageDecoratorCallFixture.kt"))

        assertEquals(
            0,
            calls.size,
            "the call reaches for the function it imports, and this one is another " +
                "package's function of the same name: " +
                calls.map { call -> "${call.path}: ${call.callee}" },
        )
    }

    /**
     * The control for the name: the same function, named in full.
     *
     * A path written in full names the symbol outright — and the symbol it
     * names is another package's function, not the decorator.
     */
    @Test
    fun `a fully qualified call to another package's function is not a call to the decorator`() {
        val calls =
            decoratorCalls(
                fixtureSources("decorator/FullyQualifiedOtherPackageDecoratorCallFixture.kt"),
            )

        assertEquals(
            0,
            calls.size,
            "the path names the symbol outright, and it is not the decorator: " +
                calls.map { call -> "${call.path}: ${call.callee}" },
        )
    }

    /**
     * The control for the name: the file's own function hides the import.
     *
     * The declaration is visible where the call stands, so the call is a call of
     * the file's own function — and the import it hides is never reached through.
     */
    @Test
    fun `a call to a local function that hides the import is not a call to the decorator`() {
        val calls = decoratorCalls(fixtureSources("decorator/LocalShadowDecoratorCallFixture.kt"))

        assertEquals(
            0,
            calls.size,
            "the file's own function hides the import where the call stands — the call " +
                "is not a call of the decorator: " +
                calls.map { call -> "${call.path}: ${call.callee}" },
        )
    }

    /**
     * The control for the alias: an import is not a call site.
     *
     * The file imports the decorator and never calls it. A gate that counted
     * imports would report a second source that does not exist.
     */
    @Test
    fun `an aliased import without a call is not a call site`() {
        val calls = decoratorCalls(fixtureSources("decorator/AliasedImportWithoutCallFixture.kt"))

        assertEquals(
            0,
            calls.size,
            "an import is not a call site — the file reaches for the decorator and " +
                "calls nothing: " +
                calls.map { call -> "${call.path}: ${call.callee}" },
        )
    }

    /**
     * The control for the alias: a mention is not a call, whatever it is named.
     *
     * The alias in a KDoc, in a comment and in a string is not a call to the
     * decorator.
     */
    @Test
    fun `a comment and a string with an alias are not calls`() {
        val calls = decoratorCalls(fixtureSources("decorator/AliasedMentionFixture.kt"))

        assertEquals(
            0,
            calls.size,
            "a mention of the alias is not a call — the parser tells a mention from " +
                "a call, whatever the call is named: " +
                calls.map { call -> "${call.path}: ${call.callee}" },
        )
    }

    /**
     * The control for the counting: a mention is not a call.
     *
     * A comment that names the function and a string that holds the name are not
     * calls to it. A gate that counted names would report a second source for the
     * documentation of the decorator.
     */
    @Test
    fun `a comment and a string are not calls`() {
        val calls = decoratorCalls(fixtureSources("decorator/DecoratorMentionFixture.kt"))

        assertEquals(
            0,
            calls.size,
            "a mention is not a call — the parser tells a call from a comment and from a " +
                "string: " + calls.map { call -> "${call.path}: ${call.callee}" },
        )
    }

    /**
     * The calls of [fqName] in [sources].
     *
     * A call is a call expression that reaches for the symbol — by its name, by
     * its alias, or written in full. A mention of the name in a comment or in a
     * string is not a call expression, and the parser does not report it as one.
     *
     * The symbol is matched *exactly*: a function of another package that
     * happens to carry the same short name is another function, and a gate that
     * counts the calls of one symbol must not count the calls of another.
     */
    private fun callsTo(
        sources: List<ProductionSource>,
        fqName: String,
    ): List<CallSite> =
        sources.flatMap { source ->
            source.references.calls
                .filter { call -> call.candidates.contains(fqName) }
                .map { call -> CallSite(path = source.path, callee = call.name) }
        }

    /** The calls of the ViewModel-store decorator in [sources]. */
    private fun decoratorCalls(sources: List<ProductionSource>): List<CallSite> = callsTo(sources, DECORATOR_NAME)

    /**
     * Is this source part of the nested path?
     *
     * The nested path is the feature graphs — the `presentation.nav` package of
     * every feature — and the helper they share
     * (`feature/nav/NavEntryDecorators.kt`). The outer path is a different
     * source: `feature/nav/Nav3State.kt` builds the outer shell's decorator
     * list, and it is the outer shell that adds the saveable-state holder.
     */
    private fun isNestedPath(source: ProductionSource): Boolean =
        source.packageName.endsWith(".presentation.nav") ||
            source.packageName.contains(".presentation.nav.") ||
            source.path.replace('\\', '/').endsWith("/$DECORATOR_SOURCE")

    /**
     * The operations the outer path performs to build its decorator list.
     *
     * Read from the syntax tree: the statements of the `buildList` block, in the
     * order the code performs them. The place a line happens to sit at is not the
     * order of the operations, and a comment that mentions an operation is not
     * one.
     */
    private fun outerDecoratorOperations(): List<String> {
        val source =
            ProductionSources.all().single { source ->
                source.path.replace('\\', '/').endsWith("/feature/nav/Nav3State.kt")
            }

        val file = KotlinPsi.file("Nav3State.kt", source.text)
        val buildList =
            file.collectDescendantsOfType<KtCallExpression>().singleOrNull { call ->
                call.calleeExpression?.text?.trim() == "buildList"
            } ?: error("the outer path must build its decorator list with `buildList`")

        val body =
            buildList.lambdaArguments
                .singleOrNull()
                ?.getLambdaExpression()
                ?.bodyExpression as? KtBlockExpression
                ?: error("the outer decorator list must be a block of operations")

        return body.statements.map { statement -> statement.text.filterNot { it.isWhitespace() } }
    }

    /** The fixture files, read the way the production scan reads its files. */
    private fun fixtureSources(vararg paths: String): List<ProductionSource> =
        paths.map { path ->
            val file = File(fixtureRoot(), path)
            check(file.isFile) { "the fixture `$path is missing from ${fixtureRoot()}" }

            ProductionSource(path = file.path, text = file.readText())
        }

    /** The directory the navigation fixtures live in. */
    private fun fixtureRoot(): String {
        val root =
            System.getProperty("jvmTestFixtures.root")
                ?: error(
                    "jvmTestFixtures.root system property is not set — " +
                        "see the jvmTest task config in shared/build.gradle.kts",
                )

        return File(root, "arch/navigation").path
    }

    /** The directory that stands in for a platform production root. */
    private fun platformFixtureRoot(): String = File(fixtureRoot(), "decorator/platform-root").path

    /** The directory that stands for a platform production root with an aliased call. */
    private fun platformAliasFixtureRoot(): String = File(fixtureRoot(), "decorator/platform-root-alias").path

    /** A call and the file it is in. */
    private data class CallSite(val path: String, val callee: String)

    private companion object {
        /** The decorator that must have one source, by its full name. */
        const val DECORATOR_NAME = "androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator"

        /** The file that must be that source. */
        const val DECORATOR_SOURCE = "feature/nav/NavEntryDecorators.kt"

        /** The saveable-state holder, which only the outer path adds, by its full name. */
        const val SAVEABLE_HOLDER = "androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator"

        /** The app's own decorators, added first. */
        const val ADD_APP = "addAll(appEntryDecorators)"

        /** The caller-supplied decorators, added after them. */
        const val ADD_CALLER = "addAll(entryDecorators)"

        /** The saveable-state holder, added last. */
        const val ADD_SAVEABLE = "add(rememberSaveableStateHolderNavEntryDecorator())"
    }
}
