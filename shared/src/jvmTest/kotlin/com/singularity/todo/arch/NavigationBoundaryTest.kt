package com.singularity.todo.arch

import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The navigation boundary, as something a build can fail on.
 *
 * ## The boundary
 *
 * Sing has two navigation levels, and they are deliberately different:
 *
 * - **intra-feature** — a screen inside a nested graph navigates within that graph
 *   through its own typed navigator (`LocalTasksNavigator`, `LocalProjectsNavigator`,
 *   `LocalNotesNavigator`, `LocalAgendaNavigator`, …);
 * - **cross-feature** — a screen that needs another feature's destination uses the
 *   app-level callback, `LocalAppNavigator`.
 *
 * Both are sanctioned. What is *not* sanctioned is a feature screen reaching into the
 * Navigation 3 runtime: holding a `NavBackStack`, adding to it, or reading `Nav3State`.
 * That is the level where "how does Navigation 3 store a stack" stops being a
 * screen author's business — and it is the level where a mistake is invisible in a
 * code review, because the import looks like any other import.
 *
 * ## What this test does *not* forbid
 *
 * The navigation infrastructure itself is allowed the Navigation 3 runtime — it has
 * to be:
 *
 * - the `feature/nav` package and everything under it — the route keys, the state,
 *   the policy, the entry contributors;
 * - the `feature/<feature>/presentation/nav` package of every feature and
 *   everything under it — the graph, the typed navigator it provides, the feature's
 *   deep-link matcher;
 * - the app shell (`App.kt`, the `shell` package, the platform shells) — it owns
 *   the outer display.
 *
 * A graph is not a screen: it *is* navigation infrastructure, and a rule that
 * prohibited it would prohibit the architecture instead of protecting it.
 *
 * ## How the sources are read
 *
 * With [CommonMainKonsistScope] — the project's existing Konsist scope over every
 * production module — so an import in a comment is not an import.
 */
@Tag("fast")
class NavigationBoundaryTest {
    private val scope = CommonMainKonsistScope.scope

    @Test
    fun `feature UI does not depend on the Navigation 3 runtime`() {
        val offenders =
            violations(
                scope.files.map { file ->
                    Source(
                        path = file.packagePath(),
                        imports = file.imports.map { it.name },
                    )
                },
            )

        assertTrue(
            offenders.isEmpty(),
            "Feature UI reached into the navigation infrastructure. A screen navigates " +
                "through its feature's typed navigator (`LocalTasksNavigator.openDetail(…)`) " +
                "or through `LocalAppNavigator` for a cross-feature destination; the " +
                "Navigation 3 stack belongs to the graph and the shell:\n" +
                offenders.joinToString("\n") { "  - $it" },
        )
    }

    /**
     * A rule that cannot fire proves nothing — this is the control for the rule above.
     *
     * The deliberately wrong source below is exactly what the issue names: a feature
     * screen that constructs a `NavBackStack` and reaches for `Nav3State`. It has to be
     * refused, or the check above passes for the wrong reason.
     */
    @Test
    fun `the rule refuses a raw back stack in a feature screen`() {
        val offenders =
            violations(
                listOf(
                    Source(
                        path = "feature/tasks/presentation/screen/HypotheticalScreen.kt",
                        imports =
                            listOf(
                                "androidx.navigation3.runtime.NavBackStack",
                                "com.singularity.todo.feature.nav.Nav3State",
                            ),
                    ),
                ),
            )

        assertEquals(
            2,
            offenders.size,
            "the rule must refuse both the raw stack and the raw state — " +
                "otherwise the check over the real tree passes for the wrong reason: $offenders",
        )
        assertTrue(
            offenders.any { it.contains("NavBackStack") } && offenders.any { it.contains("Nav3State") },
            "the refusals must name the offending import: $offenders",
        )
    }

    /**
     * The control for the exemptions: the sanctioned paths must stay allowed.
     *
     * A rule that refuses everything is as useless as one that accepts everything.
     */
    @Test
    fun `the sanctioned navigation paths stay allowed`() {
        val offenders =
            violations(
                listOf(
                    // Intra-feature: a screen uses its own typed navigator.
                    Source(
                        path = "feature/tasks/presentation/screen/HypotheticalScreen.kt",
                        imports = listOf("com.singularity.todo.feature.tasks.presentation.nav.TasksNavigator"),
                    ),
                    // Cross-feature: a screen uses the app-level callback.
                    Source(
                        path = "feature/tasks/presentation/screen/HypotheticalScreen.kt",
                        imports = listOf("com.singularity.todo.feature.nav.LocalAppNavigator"),
                    ),
                    // The graph itself: the typed navigator owns the stack it navigates.
                    Source(
                        path = "feature/tasks/presentation/nav/TasksNavigator.kt",
                        imports = listOf("androidx.navigation3.runtime.NavBackStack"),
                    ),
                    // The navigation infrastructure: the state and the stacks it owns.
                    Source(
                        path = "feature/nav/Nav3State.kt",
                        imports =
                            listOf(
                                "androidx.navigation3.runtime.NavBackStack",
                                "com.singularity.todo.feature.nav.Nav3State",
                            ),
                    ),
                ),
            )

        assertEquals(
            emptyList(),
            offenders,
            "the sanctioned navigation paths must not be refused: $offenders",
        )
    }

    /**
     * The scan has to read the tree it claims to guard.
     *
     * A check over zero files reports green exactly like a check over all of them —
     * so the scan asserts its own subject: the feature tree is there, and the feature
     * screens really do navigate (through the sanctioned paths).
     */
    @Test
    fun `the scan reads the feature tree`() {
        val featureFiles =
            scope.files.filter { file -> file.packagePath().startsWith("feature/") }

        assertTrue(
            featureFiles.isNotEmpty(),
            "the scan must see the feature tree — otherwise the boundary check above " +
                "passes over nothing",
        )

        val sanctioned =
            featureFiles
                .flatMap { file -> file.imports.map { it.name } }
                .filter { name ->
                    name == "com.singularity.todo.feature.nav.LocalAppNavigator" ||
                        name.endsWith(".presentation.nav.LocalTasksNavigator") ||
                        name.endsWith(".presentation.nav.LocalProjectsNavigator") ||
                        name.endsWith(".presentation.nav.LocalNotesNavigator") ||
                        name.endsWith(".presentation.nav.LocalAgendaNavigator")
                }

        assertTrue(
            sanctioned.isNotEmpty(),
            "the scan must see the sanctioned navigation paths — a feature screen that " +
                "navigates at all is the subject of this boundary",
        )
    }

    /** A source file, reduced to what the rule reads. */
    private data class Source(val path: String, val imports: List<String>)

    /**
     * The refusals among [sources]: `path: import — why`.
     *
     * A pure function over (path, imports) so the rule can be exercised on a
     * deliberately wrong source — the control the test above needs.
     */
    private fun violations(sources: List<Source>): List<String> =
        sources
            .filter { source -> isFeatureUi(source.path) }
            .flatMap { source ->
                source.imports.mapNotNull { name ->
                    val why = whyForbidden(name) ?: return@mapNotNull null
                    "${source.path}: $name — $why"
                }
            }

    /**
     * Is this package feature *UI* — a screen, a content block, a host?
     *
     * The navigation infrastructure is not UI, however it is filed:
     * The `feature/nav` package is the app's navigation core, and the
     * `feature/<feature>/presentation/nav` package of a feature is that feature's
     * own graph and typed navigator — the two places that are *supposed* to hold a
     * back stack.
     */
    private fun isFeatureUi(path: String): Boolean {
        if (!path.startsWith("feature/")) return false
        if (path == "feature/nav" || path.startsWith("feature/nav/")) return false
        return !isFeatureNavPackage(path)
    }

    /**
     * Is this the navigation package of a feature?
     *
     * The shape of the path, not a list of the features that exist today: a feature
     * that grows a nav package gets the exemption without a list here having to know
     * about it, and a package that is not navigation infrastructure cannot claim the
     * exemption by being named in a list.
     */
    private fun isFeatureNavPackage(path: String): Boolean =
        path.endsWith("/presentation/nav") || path.contains("/presentation/nav/")

    /** Why the import is refused, or null when it is allowed. */
    private fun whyForbidden(name: String): String? =
        when {
            name.startsWith(NAV3_RUNTIME) -> {
                "the Navigation 3 runtime belongs to the graph and the shell; a screen " +
                    "navigates through its feature navigator or `LocalAppNavigator`"
            }

            name in FORBIDDEN_APP_TYPES -> {
                "the app's stack-mutating navigation infrastructure; a screen navigates " +
                    "through its feature navigator or `LocalAppNavigator`"
            }

            else -> {
                null
            }
        }

    /** The package path of a file, e.g. `feature/tasks/presentation/nav`. */
    private fun KoFileDeclaration.packagePath(): String =
        CommonMainKonsistScope
            .sourcePath(path)
            .substringBeforeLast('/', "")
            .removePrefix("com/singularity/todo/")

    private companion object {
        /** Any type of the Navigation 3 runtime. */
        const val NAV3_RUNTIME = "androidx.navigation3."

        /**
         * The app's own stack-mutating navigation infrastructure, by exact name.
         *
         * Exact names, not a package prefix: `Nav3State` is a prefix of
         * `Nav3StateFactory`, and a prefix rule would refuse the factory too — the
         * kind of rule that looks thorough and is wrong.
         */
        val FORBIDDEN_APP_TYPES =
            setOf(
                "com.singularity.todo.feature.nav.Nav3State",
                "com.singularity.todo.feature.nav.LocalNav3State",
                "com.singularity.todo.feature.nav.Navigator",
                "com.singularity.todo.feature.nav.AppNavStacks",
                "com.singularity.todo.feature.nav.Nav3SavedState",
                "com.singularity.todo.feature.nav.appNavSavedStateConfig",
                "com.singularity.todo.feature.nav.rememberAppNavBackStack",
            )
    }
}
