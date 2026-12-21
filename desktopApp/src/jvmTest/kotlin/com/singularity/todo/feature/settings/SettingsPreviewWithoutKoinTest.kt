@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.test.helpers.assertTagSelected
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.clickSettingsTab
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test

/**
 * The settings preview is a working screen, not a picture of one.
 *
 * The settings preview substitutes the sections that own a ViewModel with the
 * shapes their owning features publish (ADR
 * `2026-12-13-the-settings-host-composes-features-through-their-entry-points`).
 * A preview has no Koin graph, so a substitution that reached for a ViewModel
 * would throw where nobody is looking: previews render in the IDE and in
 * screenshots, not in a test.
 *
 * So the screen is driven the way a user drives it. It lists its sections, the
 * user picks one, the picked section draws — with no graph anywhere. The
 * assertions are the user's, not the tree's: the name on the rail and the
 * content the section draws. How many nodes carry a word, and where the tree
 * puts them, is the implementation's business, and it changes without the
 * screen changing what the user sees.
 *
 * The section is picked through the suite's own settings-tab helper, which
 * finds the rail row and presses it. The row is located by its test tag — the
 * tag is how the test finds the control to press, not the evidence: the
 * evidence is what the screen shows after the press.
 *
 * What this test does NOT claim: that the backup section draws the backup UI.
 * The backup feature publishes no preview shape, so the settings preview names
 * that section instead of drawing it, and the backup screen's behaviour is the
 * backup feature's business — its own tests are where that is proved. What is
 * proved here is that the section is reachable, that the screen survives the
 * switch, and that the substitution keeps the section free of a ViewModel.
 */
@Tag("slow")
@Tag("slow:compose")
class SettingsPreviewWithoutKoinTest {
    @Test
    fun `the user navigates the settings sections in a preview without koin`() =
        runIsolatedComposeTest(width = 1024, height = 1400) {
            var selected by mutableStateOf(SettingsTab.Interface)
            setContent {
                SettingsPreview(selectedTab = selected, onSelectTab = { selected = it })
            }

            // The screen offers its sections: the group it starts in and the
            // sections under it.
            assertTextDisplayed("Appearance")
            assertTextDisplayed(SettingsTab.Interface.label)
            assertTextDisplayed(SettingsTab.Agenda.label)

            // The section the screen starts on is the section it draws.
            assertTextDisplayed("Preview")
            assertTextDisplayed("Theme")

            // The user picks the account section — a section that owns a
            // ViewModel, drawn through the shape its own feature publishes.
            clickSettingsTab(SettingsTab.Account.name)
            assertTextDisplayed("Active profile")

            // The user picks the tag groups — the other section that owns a
            // ViewModel.
            clickSettingsTab(SettingsTab.TagGroups.name)
            assertTextDisplayed("No tag groups yet")

            // The user picks the backup section. Nothing is claimed about what
            // it draws: the point is that the screen takes the switch and stays
            // a screen. A substitution that stopped being applied would resolve
            // a ViewModel here, and there is no graph to resolve it from.
            clickSettingsTab(SettingsTab.Backup.name)
            // The switch is proved by the rail's own selection, not by a word on
            // the screen: the rail scrolls to the picked section, so a heading
            // from the group at the top of the rail is off the screen by then —
            // and whether it is there at all depends on how tall the window is.
            assertTagSelected(TestTags.settingsTab(SettingsTab.Backup.name))

            // And back to the first section: the screen is still a settings
            // screen after the switches.
            clickSettingsTab(SettingsTab.Interface.name)
            assertTextDisplayed("Preview")
            assertTextDisplayed("Theme")
        }
}
