@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.settings

import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.profile.presentation.AccountSettingsPreview
import com.singularity.todo.feature.tags.presentation.TagGroupsSettingsPreview
import com.singularity.todo.test.helpers.assertTagExists
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.countNodesWithText
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The settings previews render without a Koin graph.
 *
 * The settings preview substitutes the sections that own a ViewModel with the
 * shapes the owning features publish (ADR
 * `2026-12-13-the-settings-host-composes-features-through-their-entry-points`).
 * A preview has no Koin graph, so a substitution that reached for a ViewModel
 * would throw where nobody is looking: previews render in the IDE and in
 * screenshots, not in a test.
 *
 * The third test is the one that matters. The first two render a section's own
 * preview shape, which proves the shape draws but says nothing about the screen
 * that composes them. The settings screen is the thing that can regress: a
 * section that reaches for a ViewModel again, a tab the `when` no longer
 * covers, an override that stops being applied. So the whole screen is
 * rendered here — the real `SettingsContent`, the real tab body, the real
 * overrides — and it is rendered with no graph at all.
 *
 * The three tests after it render the whole screen once per substituted tab,
 * because a substituted tab that is never rendered is a substitution that is
 * never checked: drop the override and the production branch takes its place,
 * the production branch resolves a ViewModel, and there is no graph here to
 * resolve it from — so the tab that is not rendered is the tab that breaks
 * silently.
 */
@Tag("slow")
@Tag("slow:compose")
class SettingsPreviewWithoutKoinTest {
    @Test
    fun `the account section draws without a koin graph`() =
        runIsolatedComposeTest {
            setContent { AccountSettingsPreview() }

            assertTextDisplayed("Active profile")
        }

    @Test
    fun `the tag groups draw without a koin graph`() =
        runIsolatedComposeTest {
            setContent { TagGroupsSettingsPreview() }

            assertTextDisplayed("No tag groups yet")
        }

    @Test
    fun `the whole settings screen draws without a koin graph`() =
        runIsolatedComposeTest {
            setContent { SettingsPreview(SettingsTab.Account) }

            // The section that owns a ViewModel, drawn through the shape its own
            // feature publishes.
            assertTextDisplayed("Active profile")
            // The screen around it: the nav rail is the settings screen's own
            // chrome, so this node existing says the whole screen drew, not
            // one section.
            assertTagExists(TestTags.settingsTab("Interface"))
        }

    @Test
    fun `the tags section draws without a koin graph`() =
        runIsolatedComposeTest {
            setContent { SettingsPreview(SettingsTab.Tags) }

            // The nav rail names the tab as well, so the section's own text is
            // the second one — the rail alone would be one.
            assertEquals(2, countNodesWithText("Tags"), "the tags section did not draw")
        }

    @Test
    fun `the tag groups section draws without a koin graph`() =
        runIsolatedComposeTest {
            setContent { SettingsPreview(SettingsTab.TagGroups) }

            assertTextDisplayed("No tag groups yet")
        }

    @Test
    fun `the backup section draws without a koin graph`() =
        runIsolatedComposeTest {
            setContent { SettingsPreview(SettingsTab.Backup) }

            // The nav rail names the tab as well, so the section's own text is
            // the second one — the rail alone would be one.
            assertEquals(2, countNodesWithText("Backup"), "the backup section did not draw")
        }
}
