package com.singularity.todo.shell.commands

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.platform.todayAt
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.helpers.DesktopShell
import com.singularity.todo.test.helpers.assertTagFocused
import com.singularity.todo.test.helpers.assertTagNotFocused
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.awaitTagGone
import com.singularity.todo.test.helpers.clickContentDescription
import com.singularity.todo.test.helpers.clickPaletteScrim
import com.singularity.todo.test.helpers.clickSheetClose
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.clickTagScrolled
import com.singularity.todo.test.helpers.pressShortcut
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.scrollToTag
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
import kotlin.time.Instant

/**
 * The palette's focus lifecycle.
 *
 * The palette is an overlay over the screen that was on top, and it borrows
 * the focus while it is open: the focus goes into the search field, and it
 * goes back to the control the person came from when the palette closes.
 *
 * The contract has three answers, and each of them is a different question:
 *
 * - a close that does not run a command gives the focus back to the control
 *   the palette was opened from;
 * - a command that leaves the person on the same screen gives it back too;
 * - a command that navigates does not: the destination has its own focus
 *   policy, and a palette that forced the focus back to a control of the old
 *   screen would take it from the new one.
 *
 * The control the focus comes back to is the task's title: it is the one
 * control in the app that both takes the focus and asks to be given it back.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class CommandPaletteFocusTest {
    @Test
    @DisplayName("the palette opens from the field that owns the keyboard")
    fun the_palette_opens_from_a_field_that_owns_the_keyboard() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            openTaskWithTheTitleFocused(koin)

            // The palette's own shortcut is the one that stands down for no
            // one: it is a chord that opens an overlay, and it takes no
            // keystroke away from the person typing.
            pressShortcut(Key.P, ctrl = true, shift = true)

            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)
            assertTagFocused(TestTags.COMMAND_PALETTE_SEARCH)
        }

    @Test
    @DisplayName("Escape gives the focus back to the control the palette was opened from")
    fun escape_gives_the_focus_back() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            openTaskWithTheTitleFocused(koin)

            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)
            assertTagFocused(TestTags.COMMAND_PALETTE_SEARCH)

            pressShortcut(Key.Escape)

            awaitTagGone(TestTags.COMMAND_PALETTE)
            // The control the person came from is still there, and the focus
            // belongs to it: a palette that closed and left the focus on the
            // floor would make the person click their way back to where they
            // were.
            assertTagFocused(TestTags.TASK_EDITOR_TITLE_INPUT)
        }

    @Test
    @DisplayName("a command that leaves the person on the same screen gives the focus back")
    fun a_command_that_stays_gives_the_focus_back() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            openTaskWithTheTitleFocused(koin)

            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)
            typeIntoTag(TestTags.COMMAND_PALETTE_SEARCH, "Schedule for today")
            pressShortcut(Key.Enter)

            awaitTagGone(TestTags.COMMAND_PALETTE)
            // The command kept the person on the same screen, so the focus
            // belongs to that screen and not to the palette that closed.
            assertTagFocused(TestTags.TASK_EDITOR_TITLE_INPUT)
        }

    @Test
    @DisplayName("a command that navigates lets the destination have the focus")
    fun a_command_that_navigates_lets_the_destination_have_the_focus() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            openTaskWithTheTitleFocused(koin)

            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)
            typeIntoTag(TestTags.COMMAND_PALETTE_SEARCH, "find")
            pressShortcut(Key.Enter)

            awaitTagGone(TestTags.COMMAND_PALETTE)

            // The destination's own policy runs: the search screen was opened to
            // be typed into, and the palette does not take the focus back to the
            // screen it was opened over.
            awaitTag(TestTags.SEARCH_INPUT)
            assertTagFocused(TestTags.SEARCH_INPUT)
        }

    @Test
    @DisplayName("the focus lands on the shell's own control when the control it came from is gone")
    fun the_fallback_is_the_shells_own_control() =
        runDesktopAppTest {
            // Nothing is focused: the palette is opened from the window
            // itself, and there is no control to come back to.
            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)

            pressShortcut(Key.Escape)

            awaitTagGone(TestTags.COMMAND_PALETTE)
            // The fallback is the shell's menu button: it is on every screen,
            // in the same place, and always focusable. A focus that landed
            // nowhere would be a focus nobody can continue from.
            assertTagFocused(TestTags.NAV_MENU_BUTTON)
        }

    @Test
    @DisplayName("the focus goes back to the control that held it, not to the one that held it before")
    fun the_focus_goes_back_to_the_control_that_held_it() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) {
            // The create screen opens on its title field: a field that is a
            // field from the start, and a field the registry knows about.
            //
            // The task detail's title is not the place to watch this: that one
            // is a field only while it holds the focus — it turns back into
            // text and leaves the registry the moment the focus goes
            // elsewhere, so it cannot be the target that stayed behind.
            clickContentDescription(DesktopShell.FAB_ADD_TASK)
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)
            assertTagFocused(TestTags.TASK_EDITOR_TITLE_INPUT)

            // The person moves the focus to a control the registry does not
            // know: the shell's own menu button. The title field is still on
            // screen, and it is still registered — but it is not where the
            // focus is any more, and it is not where the focus was when the
            // palette was opened.
            awaitTag(TestTags.NAV_MENU_BUTTON).performSemanticsAction(SemanticsActions.RequestFocus)
            assertTagFocused(TestTags.NAV_MENU_BUTTON)

            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)

            pressShortcut(Key.Escape)
            awaitTagGone(TestTags.COMMAND_PALETTE)

            // The focus goes back to the control that held it when the palette
            // was opened — not to the title field, which held it once and
            // gave it up before the palette was opened. A palette that gives
            // the focus back to a control that has had it for a while is a
            // palette that takes the focus away from the person.
            assertTagFocused(TestTags.NAV_MENU_BUTTON)
        }

    @Test
    @DisplayName("the focus goes back to the menu button when the title the person left is not a field any more")
    fun the_focus_goes_back_to_the_menu_button_and_not_to_the_title() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            openTaskWithTheTitleFocused(koin)

            // The person moves the focus to a control the registry does not
            // know: the shell's own menu button. It is asked for the focus
            // and not clicked, because a click would open the drawer and
            // take the person off the screen this is about.
            awaitTag(TestTags.NAV_MENU_BUTTON).performSemanticsAction(SemanticsActions.RequestFocus)
            assertTagFocused(TestTags.NAV_MENU_BUTTON)

            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)

            pressShortcut(Key.Escape)
            awaitTagGone(TestTags.COMMAND_PALETTE)

            // The title of a task is a field only while it holds the focus:
            // it turns back into text and leaves the registry the moment the
            // focus goes elsewhere. So the focus belongs to the control that
            // holds it now — the menu button — and the title is not a field
            // that could take it back.
            assertTagFocused(TestTags.NAV_MENU_BUTTON)
            assertTagNotFocused(TestTags.TASK_EDITOR_TITLE_INPUT)
        }

    @Test
    @DisplayName("the focus goes back to the field the palette was opened from")
    fun the_focus_goes_back_to_the_field_the_palette_was_opened_from() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            openTheTaskWithTheSubtaskFieldFocused(koin)

            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)
            assertTagFocused(TestTags.COMMAND_PALETTE_SEARCH)

            pressShortcut(Key.Escape)
            awaitTagGone(TestTags.COMMAND_PALETTE)

            // The field the person was in is the field the focus goes back to —
            // whichever field it was. A palette that gave the focus back to the
            // shell's menu button because the field was not the title would
            // make the palette's answer depend on which field it was opened
            // from.
            assertTagFocused(TestTags.SUBTASK_ADD_INPUT)
        }

    @Test
    @DisplayName("the focus goes back to the field when the palette is closed by the scrim")
    fun the_focus_goes_back_to_the_field_when_the_palette_is_closed_by_the_scrim() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            openTheTaskWithTheSubtaskFieldFocused(koin)

            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)

            // The scrim is the part of the palette that takes the clicks that
            // land outside the panel: a click there closes the palette, the
            // same way Escape does, and the focus goes back the same way too.
            clickPaletteScrim()
            awaitTagGone(TestTags.COMMAND_PALETTE)

            assertTagFocused(TestTags.SUBTASK_ADD_INPUT)
        }

    @Test
    @DisplayName("the focus goes to the shell's own control when the field is gone")
    fun the_focus_goes_to_the_shells_own_control_when_the_field_is_gone() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            openTheTaskWithTheProjectSheetFieldFocused(koin)

            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)

            // The sheet goes away while the palette is up: the field the
            // palette was opened from is not on the screen any more.
            clickSheetClose()
            awaitTagGone(TestTags.PROJECT_PICKER_SEARCH)

            pressShortcut(Key.Escape)
            awaitTagGone(TestTags.COMMAND_PALETTE)

            // A field that is gone cannot take the focus back: the focus goes
            // to the shell's own control, the same as it does when the control
            // was gone before the palette was opened.
            assertTagFocused(TestTags.NAV_MENU_BUTTON)
        }

    /**
     * Opens the task and leaves the focus on its title.
     *
     * The title is text until it is tapped, and the tap is what turns it into
     * a field — the field that asks to be given the focus back.
     */
    private suspend fun DesktopComposeUiTest.openTaskWithTheTitleFocused(koin: Koin): TaskId {
        val taskId = requireNotNull(tasks(koin).given(due = TODAY, title = TASK_TITLE).lastTaskId)
        tapTab("Today")
        awaitTag(TestTags.taskItem(TASK_TITLE)).performClick()
        awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)

        tapTaskTitle()
        assertTagFocused(TestTags.TASK_EDITOR_TITLE_INPUT)

        return taskId
    }

    /**
     * Opens the task and leaves the focus in the field that writes a subtask.
     *
     * The field is a field like any other: it owns the keyboard, and the
     * palette is allowed to open over it. It is not the title, and it is not
     * the description — the two fields the palette already knew about.
     */
    private suspend fun DesktopComposeUiTest.openTheTaskWithTheSubtaskFieldFocused(koin: Koin) {
        tasks(koin).given(due = TODAY, title = TASK_TITLE)
        tapTab("Today")
        awaitTag(TestTags.taskItem(TASK_TITLE)).performClick()
        awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)

        // The subtasks are a closed section until a tap opens it, and the row
        // that writes a new subtask is inside it.
        clickTagScrolled(TestTags.SUBTASKS_SECTION)
        awaitTag(TestTags.SUBTASK_ADD_INPUT)
        scrollToTag(TestTags.SUBTASK_ADD_INPUT)
        clickTag(TestTags.SUBTASK_ADD_INPUT)
        assertTagFocused(TestTags.SUBTASK_ADD_INPUT)
    }

    /**
     * Opens the task and leaves the focus in the field the project sheet
     * searches with.
     *
     * The sheet is a field too: it owns the keyboard, and the palette is
     * allowed to open over it. The sheet is composed in a window of its own,
     * which is why the palette cannot be closed while the sheet is up — the
     * window that holds the focus is the sheet's. So the sheet is where the
     * palette's answer is read: the field is gone, and the focus goes to the
     * shell's own control.
     */
    private suspend fun DesktopComposeUiTest.openTheTaskWithTheProjectSheetFieldFocused(koin: Koin) {
        tasks(koin).given(due = TODAY, title = TASK_TITLE)
        tapTab("Today")
        awaitTag(TestTags.taskItem(TASK_TITLE)).performClick()
        awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)

        clickTagScrolled(TestTags.TASK_EDITOR_PROJECT_ROW)
        awaitTag(TestTags.PROJECT_PICKER_SEARCH)
        clickTag(TestTags.PROJECT_PICKER_SEARCH)
        assertTagFocused(TestTags.PROJECT_PICKER_SEARCH)
    }

    private companion object {
        const val TASK_TITLE = "Focus task"

        /** Midday UTC on a Saturday, so no zone that can reach this test empties the Today tab. */
        val TEST_CLOCK = FakeClock(Instant.parse("2026-03-14T12:00:00Z"))

        /** The date the agenda's Today tab shows. */
        val TODAY: LocalDate = todayAt(TEST_CLOCK, TimeZone.UTC)

        fun testTimeZoneModule() = module { single<TimeZoneProvider> { TestTimeZone } }
    }

    private object TestTimeZone : TimeZoneProvider {
        override fun current(): TimeZone = TimeZone.UTC
    }
}
