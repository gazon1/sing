package com.singularity.todo.shell.commands

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.performClick
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.helpers.assertTagFocused
import com.singularity.todo.test.helpers.awaitAnyDisplayed
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.awaitTagGone
import com.singularity.todo.test.helpers.pressShortcut
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.tapTab
import com.singularity.todo.test.helpers.tapTaskTitle
import com.singularity.todo.test.helpers.tasks
import com.singularity.todo.test.helpers.typeIntoTag
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.koin.core.Koin
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * A command that opens a modal surface owns the focus while the surface is up.
 *
 * The date sheet and the priority sheet are sheets: on the Desktop they are
 * composed in a window of their own, and the window that holds the focus is
 * the sheet's. The palette must therefore not hand the focus back to the
 * control it was opened from — the hand-back would either be refused by the
 * window that holds the focus, or it would take the focus out of the sheet.
 *
 * What the semantics tree can say is this: the sheet is up and usable, and
 * the control under the palette does not hold the focus afterwards. The
 * window that owns the focus is not a node, so it is not what is read here.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class CommandPaletteModalSheetTest {
    @Test
    @DisplayName("the command that opens the date sheet leaves the focus to the sheet")
    fun the_date_sheet_command_leaves_the_focus_to_the_sheet() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            openTheTaskWithTheTitleFocused(koin)

            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)
            typeIntoTag(TestTags.COMMAND_PALETTE_SEARCH, "Open the date picker")
            pressShortcut(Key.Enter)

            awaitTagGone(TestTags.COMMAND_PALETTE)

            // The sheet is up and it is usable: it is the sheet the command
            // opened, not a screen the palette left behind.
            awaitAnyDisplayed(TestTags.TASK_SCHEDULING_SHEET)

            // The control the palette was opened from does not take the focus
            // back: the focus belongs to the sheet that is up.
            assertTagDoesNotHoldFocus(TestTags.TASK_EDITOR_TITLE_INPUT)
        }

    @Test
    @DisplayName("the command that opens the priority sheet leaves the focus to the sheet")
    fun the_priority_sheet_command_leaves_the_focus_to_the_sheet() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            openTheTaskWithTheTitleFocused(koin)

            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)
            typeIntoTag(TestTags.COMMAND_PALETTE_SEARCH, "Change priority")
            pressShortcut(Key.Enter)

            awaitTagGone(TestTags.COMMAND_PALETTE)

            awaitAnyDisplayed(TestTags.EDITOR_SHEET_CLOSE)

            assertTagDoesNotHoldFocus(TestTags.TASK_EDITOR_TITLE_INPUT)
        }

    @Test
    @DisplayName("a palette that is dismissed without a command still gives the focus back")
    fun a_dismissed_palette_still_gives_the_focus_back() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            openTheTaskWithTheTitleFocused(koin)

            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)

            pressShortcut(Key.Escape)
            awaitTagGone(TestTags.COMMAND_PALETTE)

            // The hand-back is not the price of the sheet commands: a palette
            // that is dismissed without running anything still gives the focus
            // back to the control it was opened from.
            assertTagFocused(TestTags.TASK_EDITOR_TITLE_INPUT)
        }

    /**
     * Asserts that no node with [tag] holds the focus.
     *
     * The counterpart of assertTagFocused, and it does not wait for the node
     * to exist: a control that turned back into text is not a control that
     * holds the focus, and the assertion is about the focus and not about the
     * shape of the screen.
     */
    private fun DesktopComposeUiTest.assertTagDoesNotHoldFocus(tag: String) {
        waitForIdle()
        val focused = onAllNodes(hasTestTag(tag) and isFocused()).fetchSemanticsNodes()
        assertTrue(
            focused.isEmpty(),
            "node with testTag '$tag' holds the focus, and the sheet that was opened owns it",
        )
    }

    /**
     * Opens the task and leaves the focus on its title.
     *
     * The title is the control the palette gives the focus back to, and it is
     * a field only while it holds the focus — so the hand-back has something
     * to give the focus to.
     */
    private suspend fun DesktopComposeUiTest.openTheTaskWithTheTitleFocused(koin: Koin) {
        tasks(koin).given(due = TODAY, title = TASK_TITLE)
        tapTab("Today")
        awaitTag(TestTags.taskItem(TASK_TITLE)).performClick()
        awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)

        tapTaskTitle()
        assertTagFocused(TestTags.TASK_EDITOR_TITLE_INPUT)
    }

    private companion object {
        const val TASK_TITLE = "Sheeted task"

        /** Midday UTC on a Saturday, so no zone that can reach this test empties the Today tab. */
        val TEST_CLOCK = FakeClock(Instant.parse("2026-03-14T12:00:00Z"))

        /** The date the agenda's Today tab shows. */
        val TODAY: LocalDate = LocalDate(2026, 3, 14)

        fun testTimeZoneModule() = module { single<TimeZoneProvider> { TestTimeZone } }
    }

    private object TestTimeZone : TimeZoneProvider {
        override fun current(): TimeZone = TimeZone.UTC
    }
}
