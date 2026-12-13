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
 * through their published entry points, and through the preview shapes those
 * features publish for a preview to draw. Everything else of those features —
 * their ViewModels, their state and intent types, their screens, their data and
 * domain packages — is their own business. The rule itself is
 * [SettingsDependencyPolicy]; it is read with Konsist's own API, so there is no
 * parser of this project's own here.
 *
 * ## What the rule does not see
 *
 * The rule reads import directives, so a *fully qualified* use of a forbidden
 * type — `com.singularity.todo.feature.tags.TagsViewModel()` written out at the
 * call site, with no import — walks past it. Closing that hole is a compiler's
 * job, not a test's: the durable answer is a Gradle module boundary with the
 * internals marked `internal`, so the fully qualified call does not compile.
 * Until such a boundary exists, this test holds the line where the dependency
 * is actually written down. It is not a compiler-enforced isolation and does
 * not pretend to be one.
 *
 * ## The two things this test does
 *
 * The controls run the rule over synthetic imports: a rule that has never been
 * seen to fire is a rule that has stopped working, and a rule that refuses
 * everything is as useless as one that accepts everything. Both sets of
 * controls go through the same rule the production check goes through, so a
 * control proves the rule that runs and not a predicate beside it.
 *
 * The production check then runs that rule over the real settings sources.
 *
 * Scope: `shared/src/commonMain/kotlin` production sources.
 */
@Tag("fast")
class SettingsHostTakesNoFeatureInternalsTest {
    companion object {
        /** The settings feature's own directory, under the `com/singularity/todo` root. */
        private const val SETTINGS_ROOT = "com/singularity/todo/feature/settings/"

        private val scope = CommonMainKonsistScope.scope

        /** The settings feature's production files. */
        private val settingsFiles: List<KoFileDeclaration> =
            scope.files.filter { CommonMainKonsistScope.sourcePath(it.path).startsWith(SETTINGS_ROOT) }

        /** The qualified names the file's import directives carry. */
        private fun KoFileDeclaration.importFqns(): List<String> = imports.map { it.name }

        /** Every import the settings feature makes, with the file it comes from. */
        private val productionImports: List<Pair<String, String>> =
            settingsFiles.flatMap { file ->
                file.importFqns().map { fqn -> CommonMainKonsistScope.sourcePath(file.path) to fqn }
            }
    }

    // ── The rule, on synthetic imports ──────────────────────────────────────

    @Test
    fun `the rule reports a foreign view model`() {
        val foreign = "com.singularity.todo.feature.tags.TagsViewModel"

        assertEquals(
            listOf(foreign),
            SettingsDependencyPolicy.violationsIn(listOf(foreign)),
            "the rule found nothing in a foreign ViewModel — the rule has stopped detecting, so " +
                "the production check below is vacuous",
        )
    }

    @Test
    fun `the rule reports a foreign screen behind a presentation package`() {
        val foreign = "com.singularity.todo.feature.tags.presentation.screen.TagGroupsScreen"

        assertEquals(
            listOf(foreign),
            SettingsDependencyPolicy.violationsIn(listOf(foreign)),
            "the rule let a foreign screen through — a screen of another feature is that " +
                "feature's business",
        )
    }

    @Test
    fun `the rule reports a wildcard import`() {
        val wildcard = "com.singularity.todo.feature.tags.*"

        assertEquals(
            listOf(wildcard),
            SettingsDependencyPolicy.violationsIn(listOf(wildcard)),
            "the rule let a wildcard import through — a wildcard names a package, not an entry point",
        )
    }

    @Test
    fun `the rule reports the offending import and leaves the allowed ones alone`() {
        val allowed = "com.singularity.todo.feature.tags.TagsSettingsEntry"
        val foreign = "com.singularity.todo.feature.backup.BackupViewModel"

        assertEquals(
            listOf(foreign),
            SettingsDependencyPolicy.violationsIn(listOf(allowed, foreign)),
            "the rule did not single out the offending import — a rule that reports everything or " +
                "nothing cannot tell a reader what to fix",
        )
    }

    @Test
    fun `the rule accepts the published entry points`() {
        SettingsDependencyPolicy.PRODUCTION_ENTRY_POINTS.values.flatten().forEach { entryPoint ->
            assertEquals(
                emptyList(),
                SettingsDependencyPolicy.violationsIn(listOf(entryPoint)),
                "the rule refused a published entry point ($entryPoint) — the contract is wrong",
            )
        }
    }

    @Test
    fun `the rule accepts the published preview apis`() {
        SettingsDependencyPolicy.PREVIEW_APIS.forEach { previewApi ->
            assertEquals(
                emptyList(),
                SettingsDependencyPolicy.violationsIn(listOf(previewApi)),
                "the rule refused a published preview API ($previewApi) — the contract is wrong",
            )
        }
    }

    @Test
    fun `the rule leaves the names outside the composed features alone`() {
        // The contract covers the three features this refactor put behind their
        // entry points. The application's own vocabulary is not one of them, and a
        // rule that read it as a composed feature's internals would refuse the
        // screen it is meant to protect.
        val outside =
            listOf(
                "com.singularity.todo.feature.nav.AppDestination",
                "com.singularity.todo.core.settings.SettingsIntent",
                "com.singularity.todo.core.ui.TestTags",
            )

        assertEquals(
            emptyList(),
            SettingsDependencyPolicy.violationsIn(outside),
            "the rule read the application's own vocabulary as a composed feature's internals",
        )
    }

    // ── The rule, over the real production sources ──────────────────────────

    @Test
    fun `the scan reads the settings feature`() {
        // A scan over nothing reports green exactly like a scan over everything, so
        // the check asserts its own subject first.
        assertTrue(
            settingsFiles.isNotEmpty(),
            "no Kotlin source found under the settings feature",
        )
        assertTrue(
            productionImports.isNotEmpty(),
            "no import found in the settings feature — the scan reads nothing, so it reports " +
                "green about no code at all",
        )
    }

    @Test
    fun `the settings feature names no feature internals`() {
        val violations = SettingsDependencyPolicy.violationsIn(productionImports.map { it.second })

        if (violations.isEmpty()) return

        val offenders =
            productionImports
                .filter { (_, fqn) -> fqn in violations }
                .joinToString("\n") { (file, fqn) -> "  - $file: $fqn" }

        fail(
            "Architectural rule violated: the settings feature may reach the backup, tags " +
                "and profile features only through their published entry points, and through " +
                "the preview shapes those features publish. Another feature's ViewModel, state, " +
                "event, intent or screen belongs to that feature; ask it for an entry point " +
                "instead. Offenders:\n" +
                offenders +
                "\nSee ADR " +
                "2026-12-13-the-settings-host-composes-features-through-their-entry-points.",
        )
    }
}
