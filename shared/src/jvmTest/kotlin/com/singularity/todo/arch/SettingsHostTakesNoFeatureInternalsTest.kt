package com.singularity.todo.arch

import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The Settings host names no other feature's internals.
 *
 * ## The defect this exists to prevent
 *
 * `feature/settings/SettingsScreen.kt` is the Settings destination: the tabs,
 * the preferences, the rail and the sheet. Six of its tabs show another
 * feature's content, and the host reached into those features for it — it
 * resolved their ViewModels (`koinViewModel<TagsViewModel>()`), imported their
 * screens and their intent types, and wired their file pickers.
 *
 * That reach is not a naming problem. A ViewModel resolved by the host belongs
 * to the host's composition, but the *behaviour* it carried belonged to another
 * feature: the backup tab's restore confirmation and the tags tab's undo
 * countdown were edited in the settings feature and tested nowhere near it. ADR
 * `2026-12-13-the-settings-host-composes-features-through-their-entry-points`
 * puts each section behind its owning feature's entry point; this test is what
 * holds that line.
 *
 * ## The rule
 *
 * The settings feature may name the backup, tags and profile features only
 * through their published entry points. Everything else of those features —
 * their ViewModels, their state and intent types, their screens, their data and
 * domain packages — is their own business.
 *
 * The rule is read with Konsist's own API: the scope finds the production files
 * and hands out their import directives, and the rule is a comparison of the
 * qualified names those directives carry. There is no parser of this project's
 * own here.
 *
 * ## What the rule does not see
 *
 * An import directive is what Konsist reads, so a *fully qualified* use of a
 * forbidden type — `com.singularity.todo.feature.tags.TagsViewModel()` written
 * out at the call site, with no import — walks past it. Closing that hole is a
 * compiler's job, not a test's: the durable answer is a Gradle module boundary
 * with the internals marked `internal`, so the fully qualified call does not
 * compile. Until such a boundary exists, this test holds the line where the
 * dependency is actually written down.
 *
 * Scope: `shared/src/commonMain/kotlin` production sources.
 */
@Tag("fast")
class SettingsHostTakesNoFeatureInternalsTest {
    companion object {
        /** The settings feature's own directory, under the `com/singularity/todo` root. */
        private const val SETTINGS_ROOT = "com/singularity/todo/feature/settings/"

        /** The file that composes the sections other features own: the host. */
        private const val HOST_FILE = "com/singularity/todo/feature/settings/SettingsScreen.kt"

        /**
         * The features the Settings host composes, and the entry points it may name
         * in each of them.
         *
         * Each entry point is a feature's own published way into the settings
         * section it owns: it resolves its own ViewModel and brings its own wiring,
         * so the host names the section and nothing behind it. The list is exact on
         * purpose — a rename or a new section trips the gate and forces the change
         * to be made deliberately, in the same commit that makes it.
         */
        private val FEATURE_ENTRY_POINTS: Map<String, Set<String>> =
            mapOf(
                "com.singularity.todo.feature.backup" to
                    setOf(
                        "com.singularity.todo.feature.backup.BackupSettingsEntry",
                    ),
                "com.singularity.todo.feature.tags" to
                    setOf(
                        "com.singularity.todo.feature.tags.TagsSettingsEntry",
                        "com.singularity.todo.feature.tags.presentation.TagGroupsSettingsEntry",
                        "com.singularity.todo.feature.tags.presentation.TagGroupsSettingsPreview",
                    ),
                "com.singularity.todo.feature.profile" to
                    setOf(
                        "com.singularity.todo.feature.profile.presentation.AccountSettingsPreview",
                        "com.singularity.todo.feature.profile.presentation.AccountSettingsScreen",
                    ),
            )

        private val scope = CommonMainKonsistScope.scope

        /** The settings feature's production files. */
        private val settingsFiles: List<KoFileDeclaration> =
            scope.files.filter { CommonMainKonsistScope.sourcePath(it.path).startsWith(SETTINGS_ROOT) }

        /** The host: the file that composes the sections other features own. */
        private val host: KoFileDeclaration =
            settingsFiles.singleOrNull { CommonMainKonsistScope.sourcePath(it.path) == HOST_FILE }
                ?: error("$HOST_FILE not found in the settings feature")

        /** The qualified names the file's import directives carry. */
        private fun KoFileDeclaration.importFqns(): List<String> = imports.map { it.name }

        /**
         * Whether [fqn] names something of one of the three composed features that
         * is not one of their published entry points.
         *
         * A wildcard import (`com.singularity.todo.feature.tags.*`) names a package,
         * not an entry point, and is refused with everything else.
         */
        private fun isForbidden(fqn: String): Boolean =
            FEATURE_ENTRY_POINTS.keys.any { feature ->
                fqn == feature || fqn.startsWith("$feature.")
            } && FEATURE_ENTRY_POINTS.values.flatten().none { fqn in it }
    }

    @Test
    fun `the scan reads the settings feature`() {
        // A scan over nothing reports green exactly like a scan over everything, so
        // the rule asserts its own subject first.
        assertTrue(
            settingsFiles.isNotEmpty(),
            "no Kotlin source found under the settings feature",
        )
        assertTrue(
            host.importFqns().isNotEmpty(),
            "no import found in the settings host",
        )
    }

    @Test
    fun `the settings feature names no feature internals`() {
        val offenders =
            settingsFiles.flatMap { file ->
                file
                    .importFqns()
                    .filter { isForbidden(it) }
                    .map { "${CommonMainKonsistScope.sourcePath(file.path)}: $it" }
            }

        if (offenders.isEmpty()) return

        fail(
            "Architectural rule violated: the settings feature may reach the backup, tags " +
                "and profile features only through their published entry points. Another " +
                "feature's ViewModel, state, event, intent or screen belongs to that feature; " +
                "ask it for an entry point instead. Offenders:\n" +
                offenders.joinToString("\n") { "  - $it" } +
                "\nSee ADR " +
                "2026-12-13-the-settings-host-composes-features-through-their-entry-points.",
        )
    }

    @Test
    fun `the published entry points stay reachable from the host`() {
        val imported = host.importFqns().toSet()

        val unreachable =
            FEATURE_ENTRY_POINTS.values
                .flatten()
                .filterNot { it in imported }

        assertEquals(
            emptyList<String>(),
            unreachable,
            "an entry point the gate allows is not composed by the host any more. An allowance " +
                "nobody uses is a hole waiting for a caller: compose it, or drop it from the " +
                "allow-list.",
        )
    }

    /**
     * Positive control: the rule is proven able to fire.
     *
     * A rule that has never been seen to fire is a rule that has stopped working —
     * the state the rules above are in today, and the state a broken scanner is in
     * too. The control runs the rule over a qualified name that breaks it.
     */
    @Test
    fun positiveControlDetectsAFeatureInternal() {
        assertTrue(
            isForbidden("com.singularity.todo.feature.tags.TagsViewModel"),
            "the rule found nothing in a foreign ViewModel — the rule has stopped detecting, so " +
                "the rule above is vacuous",
        )
        assertTrue(
            isForbidden("com.singularity.todo.feature.backup.BackupScreen"),
            "the rule found nothing in a foreign screen — the rule has stopped detecting",
        )
        assertTrue(
            isForbidden("com.singularity.todo.feature.profile.presentation.AccountSettingsViewModel"),
            "the rule found nothing in a foreign ViewModel behind a presentation package — the " +
                "rule has stopped detecting",
        )
        assertTrue(
            isForbidden("com.singularity.todo.feature.tags.*"),
            "the rule let a wildcard import through — a wildcard names a package, not an entry point",
        )
    }

    /**
     * The control for the test above: a rule that refuses everything is as useless
     * as one that accepts everything. Every published entry point must pass.
     */
    @Test
    fun positiveControlLetsTheEntryPointsThrough() {
        FEATURE_ENTRY_POINTS.values.flatten().forEach { entryPoint ->
            assertTrue(
                !isForbidden(entryPoint),
                "the rule refused a published entry point ($entryPoint) — the allow-list is wrong",
            )
        }

        // The routing vocabulary is the shell's shared language, not another
        // feature's internals.
        assertTrue(
            !isForbidden("com.singularity.todo.feature.nav.AppDestination"),
            "the rule read the application's routing vocabulary as a feature's internals",
        )
    }
}
