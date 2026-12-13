package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Settings host names no other feature internals.
 *
 * ## The defect this exists to prevent
 *
 * `feature/settings/SettingsScreen.kt` is the Settings destination: the tabs,
 * the preferences, the rail and the sheet. Six of its tabs show another
 * feature content, and the host reached into those features for it — it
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
 * ## What the rule forbids
 *
 * The rule itself lives in [SettingsFeatureBoundary], apart from this test, so
 * that it can be run over a synthetic import without the settings feature's own
 * sources in the picture — a guard that has never fired is indistinguishable
 * from one that is not looking.
 *
 * In short: the host may name another feature only through that feature's
 * published entry point, and the rest of the settings feature may not name
 * another feature's implementation at all.
 *
 * ## The scan is lexical because a name is a piece of text
 *
 * The same reasoning as `MviBoundaryTest`: every forbidden dependency shows up
 * as a name — an import line, or a fully qualified name written out where it
 * is used. A name in a comment is prose, not a dependency, so the comment lines
 * are not read. The scan asserts its own subject first — a scan over nothing
 * reports green exactly like a scan over everything.
 */
@Tag("fast")
class SettingsHostTakesNoFeatureInternalsTest {
    private val sources = SettingsFeatureBoundary.sources()

    private val imports = SettingsFeatureBoundary.imports()

    private val references = SettingsFeatureBoundary.references()

    @Test
    fun `the scan reads the settings feature`() {
        assertTrue(sources.isNotEmpty(), "no Kotlin source found under the settings feature")
        assertTrue(imports.isNotEmpty(), "no import found under the settings feature")
        assertTrue(references.isNotEmpty(), "no reference found under the settings feature")
        assertEquals(
            1,
            sources.count { SettingsFeatureBoundary.isHost(it) },
            "the host file is expected exactly once under the settings feature",
        )
    }

    @Test
    fun `the settings host names only the entry points it composes`() {
        val offenders = SettingsFeatureBoundary.hostOffenders(references)

        assertEquals(
            emptyList<String>(),
            offenders,
            "the settings host must reach another feature through its entry point, not through " +
                "its ViewModel or its screen. Compose the feature's entry point (for example " +
                "TagsSettingsEntry) instead, or add the entry point to the list the gate allows. " +
                "See ADR " +
                "2026-12-13-the-settings-host-composes-features-through-their-entry-points.",
        )
    }

    @Test
    fun `the rest of the settings feature names no other feature internals`() {
        val offenders = SettingsFeatureBoundary.featureOffenders(references)

        assertEquals(
            emptyList<String>(),
            offenders,
            "the settings feature may not reach into another feature's implementation. Another " +
                "feature's ViewModel, state, event, intent or screen belongs to that feature; " +
                "ask it for an entry point instead. See ADR " +
                "2026-12-13-the-settings-host-composes-features-through-their-entry-points.",
        )
    }

    @Test
    fun `the allow-list names no entry point the host stopped using`() {
        val used = references.filter { (file, _) -> SettingsFeatureBoundary.isHost(file) }.map { it.second }
        val stale = SettingsFeatureBoundary.HOST_ENTRY_POINTS.filterNot { it in used }

        assertEquals(
            emptyList<String>(),
            stale,
            "the gate allows entry points the host no longer composes. An allowance nobody uses " +
                "is a hole waiting for a caller: drop it from the list, or compose it.",
        )
    }

    // ── the rules, run over synthetic imports ──────────────────────────────────

    @Test
    fun `the rule sees a foreign view model in the host when one is there`() {
        val offenders =
            SettingsFeatureBoundary.hostOffenders(
                listOf(
                    File(SettingsFeatureBoundary.HOST_FILE) to
                        "com.singularity.todo.feature.tags.TagsViewModel",
                ),
            )

        assertEquals(1, offenders.size, "expected the foreign view model to be flagged: $offenders")
        assertTrue(
            offenders.single().contains("TagsViewModel"),
            "the offender is not the one asked about: $offenders",
        )
    }

    @Test
    fun `the rule sees a foreign implementation screen in the host when one is there`() {
        val offenders =
            SettingsFeatureBoundary.hostOffenders(
                listOf(
                    File(SettingsFeatureBoundary.HOST_FILE) to
                        "com.singularity.todo.feature.tags.presentation.screen.TagsScreen",
                ),
            )

        assertEquals(1, offenders.size, "expected the foreign screen to be flagged: $offenders")
        assertTrue(
            offenders.single().contains("TagsScreen"),
            "the offender is not the one asked about: $offenders",
        )
    }

    @Test
    fun `the rule sees a wildcard import of another feature when one is there`() {
        val offenders =
            SettingsFeatureBoundary.hostOffenders(
                listOf(
                    File(SettingsFeatureBoundary.HOST_FILE) to
                        "com.singularity.todo.feature.tags.*",
                ),
            )

        assertEquals(1, offenders.size, "expected the wildcard import to be flagged: $offenders")
        assertTrue(
            offenders.single().contains("feature.tags.*"),
            "the offender is not the one asked about: $offenders",
        )
    }

    @Test
    fun `the rule sees a foreign implementation screen outside the host when one is there`() {
        val offenders =
            SettingsFeatureBoundary.featureOffenders(
                listOf(
                    File("screens/InterfaceSettingsScreen.kt") to
                        "com.singularity.todo.feature.tasks.presentation.screen.TasksScreen",
                ),
            )

        assertEquals(1, offenders.size, "expected the foreign screen to be flagged: $offenders")
        assertTrue(
            offenders.single().contains("TasksScreen"),
            "the offender is not the one asked about: $offenders",
        )
    }

    @Test
    fun `the rule sees a foreign data package outside the host when one is there`() {
        val offenders =
            SettingsFeatureBoundary.featureOffenders(
                listOf(
                    File("SettingsViewModel.kt") to
                        "com.singularity.todo.feature.agenda.data.SavedAgendaViewsStore",
                ),
            )

        assertEquals(1, offenders.size, "expected the foreign data package to be flagged: $offenders")
        assertTrue(
            offenders.single().contains("data"),
            "the offender is not the one asked about: $offenders",
        )
    }

    @Test
    fun `the rule lets an entry point through`() {
        val offenders =
            SettingsFeatureBoundary.hostOffenders(
                listOf(
                    File(SettingsFeatureBoundary.HOST_FILE) to
                        "com.singularity.todo.feature.tags.TagsSettingsEntry",
                    File(SettingsFeatureBoundary.HOST_FILE) to
                        "com.singularity.todo.feature.nav.AppDestination",
                ),
            )

        assertTrue(offenders.isEmpty(), "an entry point or shared vocabulary was read as an internal: $offenders")
    }

    @Test
    fun `the rule sees a fully qualified foreign view model when one is there`() {
        val offenders =
            SettingsFeatureBoundary.featureOffenders(
                listOf(
                    File("SettingsViewModel.kt") to
                        "com.singularity.todo.feature.tags.TagsViewModel",
                ),
            )

        assertEquals(1, offenders.size, "expected the fully qualified view model to be flagged: $offenders")
        assertTrue(
            offenders.single().contains("TagsViewModel"),
            "the offender is not the one asked about: $offenders",
        )
    }

    @Test
    fun `the rule sees a fully qualified foreign screen in the host when one is there`() {
        val offenders =
            SettingsFeatureBoundary.hostOffenders(
                listOf(
                    File(SettingsFeatureBoundary.HOST_FILE) to
                        "com.singularity.todo.feature.tags.presentation.screen.TagsScreen",
                ),
            )

        assertEquals(1, offenders.size, "expected the fully qualified screen to be flagged: $offenders")
        assertTrue(
            offenders.single().contains("TagsScreen"),
            "the offender is not the one asked about: $offenders",
        )
    }

    @Test
    fun `the rule sees an aliased foreign view model in the scan when one is there`() {
        val found =
            SettingsFeatureBoundary.referencesIn(
                File("SettingsViewModel.kt"),
                "import com.singularity.todo.feature.tags.TagsViewModel as VM",
            )

        assertEquals(1, found.size, "expected the import to be read: $found")
        assertEquals(
            "com.singularity.todo.feature.tags.TagsViewModel",
            found.single().second,
            "the alias hid the name: $found",
        )
    }

    @Test
    fun `the rule lets a fully qualified entry point through`() {
        val offenders =
            SettingsFeatureBoundary.hostOffenders(
                listOf(
                    File(SettingsFeatureBoundary.HOST_FILE) to
                        "com.singularity.todo.feature.tags.TagsSettingsEntry",
                ),
            )

        assertTrue(offenders.isEmpty(), "a fully qualified entry point was read as an internal: $offenders")
    }

    @Test
    fun `the scan reads a fully qualified reference out of a line of code`() {
        val found =
            SettingsFeatureBoundary.referencesIn(
                File("SettingsViewModel.kt"),
                "    val tags: TagsViewModel = com.singularity.todo.feature.tags.TagsViewModel()",
            )

        assertEquals(1, found.size, "expected the reference to be read: $found")
        assertEquals(
            "com.singularity.todo.feature.tags.TagsViewModel",
            found.single().second,
            "the reference is not the one asked about: $found",
        )
    }

    @Test
    fun `the scan reads nothing out of a comment`() {
        val found =
            SettingsFeatureBoundary.referencesIn(
                File("SettingsNavigator.kt"),
                " * see [com.singularity.todo.feature.auth.AuthIntent.AttachAccount] to attach",
            )

        assertTrue(found.isEmpty(), "a comment was read as a dependency: $found")
    }

    @Test
    fun `the rule lets shared domain vocabulary through`() {
        val offenders =
            SettingsFeatureBoundary.featureOffenders(
                listOf(
                    File("SettingsViewModel.kt") to
                        "com.singularity.todo.feature.tasks.domain.model.TaskId",
                    File("screens/InterfaceSettingsScreen.kt") to
                        "com.singularity.todo.feature.tasks.presentation.model.TaskUi",
                    File("SettingsViewModel.kt") to
                        "com.singularity.todo.feature.settings.SettingsViewModel",
                ),
            )

        assertTrue(offenders.isEmpty(), "shared vocabulary was read as an internal: $offenders")
    }
}
