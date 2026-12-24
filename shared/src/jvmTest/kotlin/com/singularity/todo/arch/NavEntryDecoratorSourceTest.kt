package com.singularity.todo.arch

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
 * - the ViewModel-store decorator is created in exactly one production place —
 *   `feature/nav/NavEntryDecorators.kt`. Two call sites means two places for the
 *   ordering to drift;
 * - the nested path (`rememberAppEntryDecorators`) stays free of the
 *   saveable-state holder: the nested graphs do not own that responsibility, the
 *   outer shell does;
 * - the outer path keeps the order above.
 *
 * ## How the sources are read
 *
 * With [CommonMainKonsistScope] — the project's existing Konsist scope over every
 * production module — for the common sources, and over the platform production
 * roots for the platform ones. A call site in `jvmMain` is as much a second
 * source as one in `commonMain`, and a gate that cannot see it is a gate over
 * less code.
 *
 * The order is read from the source text. An order gate has to name the order,
 * and there is no other way to name it: the composed list is handed to
 * `NavDisplay` and never comes back out.
 */
@Tag("fast")
class NavEntryDecoratorSourceTest {
    private val scope = CommonMainKonsistScope.scope

    @Test
    fun `the ViewModel-store decorator is created in one production place`() {
        val commonMainSources =
            scope.files.filter { file ->
                file.imports.any { it.name == DECORATOR_IMPORT }
            }

        assertEquals(
            1,
            commonMainSources.size,
            "the ViewModel-store decorator must have one source, not several — every " +
                "extra call site is another place for the decorator order to drift: " +
                commonMainSources.map { it.path },
        )

        val source = commonMainSources.single()
        assertTrue(
            source.path.replace('\\', '/').endsWith("/$DECORATOR_SOURCE"),
            "the ViewModel-store decorator belongs to $DECORATOR_SOURCE, not to " +
                "${source.path}",
        )
        assertTrue(
            source.text.contains("rememberViewModelStoreNavEntryDecorator("),
            "the source must actually call the decorator — an import alone is not a source",
        )

        val platformSources = platformFilesImporting(DECORATOR_IMPORT)
        assertEquals(
            emptyList(),
            platformSources,
            "the platform sources must not create the ViewModel-store decorator — " +
                "`$DECORATOR_SOURCE` is the one place that does",
        )
    }

    @Test
    fun `the outer path orders the decorators app, caller, saveable`() {
        val text = nav3StateText()

        val app = text.indexOf(APP_MARKER)
        val caller = text.indexOf(CALLER_MARKER)
        val saveable = text.indexOf(SAVEABLE_MARKER)

        listOf(APP_MARKER to app, CALLER_MARKER to caller, SAVEABLE_MARKER to saveable).forEach { (marker, at) ->
            assertTrue(
                at >= 0,
                "the outer path must add `$marker` — the decorator order cannot be read " +
                    "if the marker is gone (renaming it means updating this gate; that is " +
                    "what an order gate is for)",
            )
        }

        assertTrue(
            app < caller && caller < saveable,
            "the outer decorator order must be ViewModel store → caller decorators → " +
                "SaveableStateHolder. The saveable-state holder provides the " +
                "`SavedStateHandle` the ViewModel store needs, so it comes last; the " +
                "caller's decorators keep the order the caller gave them.",
        )
    }

    @Test
    fun `the nested path adds no saveable-state holder`() {
        val text = decoratorSourceText()

        assertTrue(
            text.contains("rememberViewModelStoreNavEntryDecorator("),
            "the nested path must apply the ViewModel-store decorator",
        )
        assertTrue(
            !text.contains("rememberSaveableStateHolderNavEntryDecorator"),
            "the nested graphs must not gain a saveable-state holder — that is the outer " +
                "shell's responsibility, and a nested graph that added one would give every " +
                "nested entry a second saveable scope",
        )
    }

    /** The text of the outer path's state holder. */
    private fun nav3StateText(): String =
        scope
            .files
            .single { file -> file.path.replace('\\', '/').endsWith("/feature/nav/Nav3State.kt") }
            .text

    /** The text of the file that owns the app's ViewModel-store decorator. */
    private fun decoratorSourceText(): String =
        scope
            .files
            .single { file -> file.path.replace('\\', '/').endsWith("/$DECORATOR_SOURCE") }
            .text

    /**
     * The platform production files that import [fqn].
     *
     * The platform source sets are not part of the Konsist scope, so they are read
     * as sources — an import is a line of text, and every forbidden dependency
     * would appear as one.
     */
    private fun platformFilesImporting(fqn: String): List<String> =
        (System.getProperty("platformProductionRoots") ?: "")
            .split(File.pathSeparator)
            .filter { it.isNotBlank() }
            .flatMap { root ->
                File(root)
                    .walkTopDown()
                    .filter { it.isFile && it.extension == "kt" }
                    .filter { file ->
                        file.readLines().any { it.trim() == "import $fqn" }
                    }.map { it.path }
            }

    private companion object {
        /** The decorator that must have one source. */
        const val DECORATOR_IMPORT = "androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator"

        /** The file that must be that source. */
        const val DECORATOR_SOURCE = "feature/nav/NavEntryDecorators.kt"

        /** The app's own decorators, added first. */
        const val APP_MARKER = "addAll(appEntryDecorators)"

        /** The caller-supplied decorators, added after them. */
        const val CALLER_MARKER = "addAll(entryDecorators)"

        /** The saveable-state holder, added last. */
        const val SAVEABLE_MARKER = "rememberSaveableStateHolderNavEntryDecorator()"
    }
}
