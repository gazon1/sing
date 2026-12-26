@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.focus

import androidx.compose.ui.test.DesktopComposeUiTest
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.test.helpers.DesktopShell
import com.singularity.todo.test.helpers.assertTagTextEquals
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.awaitTagGone
import com.singularity.todo.test.helpers.clickContentDescription
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.focusTrailAfterTabs
import com.singularity.todo.test.helpers.focusedTag
import com.singularity.todo.test.helpers.pressShiftTab
import com.singularity.todo.test.helpers.pressTab
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.tapTab
import com.singularity.todo.test.helpers.tasks
import com.singularity.todo.test.helpers.typeIntoTag
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Where the Tab key takes the focus, and where it does not.
 *
 * Compose already traverses: it visits the focusable controls in the order they are
 * drawn, skips the disabled and the hidden ones, and wraps around the ends of a form.
 * Most of this test is that behaviour, asserted — the point of the test is that the
 * default is *good enough* and does not need a hand-written order to be right.
 *
 * Two places are not:
 *
 * - A **title** is one logical line of text that happens to be drawn over three, and a
 *   multiline field swallows the Tab key and writes a tab character into the text
 *   instead. The character is noise in a task's name, and the key is the keyboard's
 *   way of saying "the next field". The title says so explicitly, and only the title.
 * - A **rich editor** is a place where the Tab key *means* something: it indents. That
 *   meaning is the product's, and this test proves it survives — a global Tab handler
 *   would have taken it away.
 *
 * Every assertion here reads the focus *after* the key: the traversal is not "a key
 * event was dispatched", it is "the focus is here now".
 */
@Tag("slow")
@Tag("slow:compose")
class TabTraversalTest {
    @Test
    fun `the create form walks from the title to the description and back`() =
        runDesktopAppTest {
            clickContentDescription(DesktopShell.FAB_ADD_TASK)
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)

            pressTab()
            assertEquals(
                TestTags.TASK_EDITOR_DESCRIPTION_INPUT,
                focusedTag(),
                "the Tab key moves the focus from the title to the description",
            )

            pressShiftTab()
            assertEquals(
                TestTags.TASK_EDITOR_TITLE_INPUT,
                focusedTag(),
                "the Shift+Tab key walks the focus back to the title",
            )
        }

    @Test
    fun `the tab key does not write a tab character into the title`() =
        runDesktopAppTest {
            clickContentDescription(DesktopShell.FAB_ADD_TASK)
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)
            typeIntoTag(TestTags.TASK_EDITOR_TITLE_INPUT, "Buy milk")

            pressTab()

            assertTagTextEquals(TestTags.TASK_EDITOR_TITLE_INPUT, "Buy milk")
        }

    @Test
    fun `the title's own override does not trap the traversal at the ends of the form`() =
        runDesktopAppTest {
            clickContentDescription(DesktopShell.FAB_ADD_TASK)
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)
            typeIntoTag(TestTags.TASK_EDITOR_TITLE_INPUT, "Buy milk")

            // Forwards, into the form: the title hands the key to the next field,
            // which is the last one — the rich editor.
            pressTab()
            assertEquals(
                TestTags.TASK_EDITOR_DESCRIPTION_INPUT,
                focusedTag(),
                "the Tab key moves the focus from the title to the description",
            )

            // The editor is the end of the form, and there the key belongs to the
            // document: the editor writes a tab character and keeps the focus
            // where the person is typing. That is the editor's own contract, and
            // the traversal does not take the key away from it.
            typeIntoTag(TestTags.TASK_EDITOR_DESCRIPTION_INPUT, "abc")
            pressTab()
            assertTagTextEquals(
                TestTags.TASK_EDITOR_DESCRIPTION_INPUT,
                "abc\t",
            )
            assertEquals(
                TestTags.TASK_EDITOR_DESCRIPTION_INPUT,
                focusedTag(),
                "the editor keeps the focus; the key was the document's",
            )

            // Backwards out of the end of the form: the traversal is not stuck at
            // the boundary — the same key, in the other direction, walks out.
            pressShiftTab()
            assertEquals(
                TestTags.TASK_EDITOR_TITLE_INPUT,
                focusedTag(),
                "the Shift+Tab key walks the focus back out of the editor",
            )

            // And backwards out of the start of the form: the walk continues into
            // the screen's own controls instead of stopping at the title.
            pressShiftTab()
            assertEquals(
                TestTags.TOP_BAR_BACK_BUTTON,
                focusedTag(),
                "the Shift+Tab key walks out of the form, backwards",
            )

            // Neither of the two keys wrote a tab character into the title: the
            // override moves the focus, it does not touch the text.
            assertTagTextEquals(TestTags.TASK_EDITOR_TITLE_INPUT, "Buy milk")
        }

    @Test
    fun `the rich editor keeps the tab key for itself`() =
        runDesktopAppTest {
            clickContentDescription(DesktopShell.FAB_ADD_TASK)
            awaitTag(TestTags.TASK_EDITOR_DESCRIPTION_INPUT)
            clickTag(TestTags.TASK_EDITOR_DESCRIPTION_INPUT)
            typeIntoTag(TestTags.TASK_EDITOR_DESCRIPTION_INPUT, "abc")

            // The editor is where the Tab key belongs to the document: the editor
            // writes a tab character at the cursor and keeps the focus where the
            // person is typing.
            //
            // The document is the part that matters. A key that was merely
            // swallowed — eaten by a handler that does nothing — would leave the
            // focus in the editor as well, and the two are told apart only by the
            // text: the editor's own action is the character in the document.
            pressTab()

            assertTagTextEquals(
                TestTags.TASK_EDITOR_DESCRIPTION_INPUT,
                "abc\t",
            )
            assertEquals(
                TestTags.TASK_EDITOR_DESCRIPTION_INPUT,
                focusedTag(),
                "the Tab key stays in the editor",
            )

            // Shift+Tab is not the editor's meaning, so it walks the focus back out.
            pressShiftTab()
            assertEquals(
                TestTags.TASK_EDITOR_TITLE_INPUT,
                focusedTag(),
                "the Shift+Tab key walks the focus out of the editor",
            )
        }

    @Test
    fun `the search screen walks from the field to the mode switch and back`() =
        runDesktopAppTest {
            tapTab(DesktopShell.SEARCH)
            awaitTag(TestTags.SEARCH_INPUT)

            pressTab()
            assertEquals(TestTags.SEARCH_MODE_WORD, focusedTag())

            pressTab()
            assertEquals(TestTags.SEARCH_MODE_CONTAINS, focusedTag())

            pressShiftTab()
            assertEquals(TestTags.SEARCH_MODE_WORD, focusedTag())
        }

    /**
     * The walk over a control the screen has not put on it.
     *
     * The search screen's clear button is on the field only while there is a
     * query to clear. It is the same control in both states, and the walk
     * treats the two states differently: while the button is not there, the
     * walk does not stop at the place it would be drawn in, and while it is
     * there, the walk stops at it. A *disabled* control is skipped in both
     * states, so the pair of states is what tells the two apart — and the
     * assertions read the focus after every key, so what is being measured is
     * where the focus went, not that a key was sent.
     */
    @Test
    fun `the traversal skips a control the screen has not put on it`() =
        runDesktopAppTest {
            tapTab(DesktopShell.SEARCH)
            awaitTag(TestTags.SEARCH_INPUT)

            // The clear button is a control the search screen puts on the field
            // only while there is something to clear. With an empty query it is
            // not on the screen at all — there is no target for the traversal to
            // visit — so the walk out of the field goes straight to the mode
            // switch.
            pressTab()
            assertEquals(
                TestTags.SEARCH_MODE_WORD,
                focusedTag(),
                "the control that is not on the screen is not a stop on the way out " +
                    "of the field",
            )
            pressShiftTab()
            assertEquals(
                TestTags.SEARCH_INPUT,
                focusedTag(),
                "the walk back into the field does not stop at the hidden control " +
                    "either",
            )

            // The same control, on the screen: it takes the place in the walk
            // that it is drawn in — between the field and the mode switch — and
            // the walk stops there in both directions.
            typeIntoTag(TestTags.SEARCH_INPUT, "milk")
            awaitTag(TestTags.SEARCH_CLEAR_BUTTON)

            pressTab()
            assertEquals(
                TestTags.SEARCH_CLEAR_BUTTON,
                focusedTag(),
                "the control takes its place in the walk when it is on the screen",
            )
            pressTab()
            assertEquals(
                TestTags.SEARCH_MODE_WORD,
                focusedTag(),
                "the walk continues past the control to the mode switch",
            )
            pressShiftTab()
            assertEquals(
                TestTags.SEARCH_CLEAR_BUTTON,
                focusedTag(),
                "the walk backwards stops at the control as well",
            )
            pressShiftTab()
            assertEquals(
                TestTags.SEARCH_INPUT,
                focusedTag(),
                "the walk backwards reaches the field",
            )
        }

    @Test
    fun `the notes screen walks from the search field to the quick add`() =
        runDesktopAppTest {
            tapTab("Notes")
            awaitTag(TestTags.NOTES_SEARCH_INPUT)
            awaitTag(TestTags.NOTES_QUICK_ADD_INPUT)

            clickTag(TestTags.NOTES_SEARCH_INPUT)
            assertEquals(TestTags.NOTES_SEARCH_INPUT, focusedTag())

            pressTab()
            assertEquals(
                TestTags.NOTES_QUICK_ADD_INPUT,
                focusedTag(),
                "the Tab key walks from the search field to the quick add",
            )

            pressShiftTab()
            assertEquals(
                TestTags.NOTES_SEARCH_INPUT,
                focusedTag(),
                "the Shift+Tab key walks back to the search field",
            )
        }

    @Test
    fun `the task detail's top bar controls are reachable by tab`() =
        runDesktopAppTest { koin ->
            tasks(koin).given(due = LocalDate(2026, 12, 24), title = "Buy milk")
            tasks(koin).open("Buy milk")
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)

            // The walk is long enough to reach the last of the screen's own
            // controls — the shell's menu button, the window's menu bar, the
            // screen's back arrow, the editor's AI button and its overflow menu —
            // and no longer: a walk that ran on would leave the window and trail
            // off into whatever the desktop shell has next.
            val trail = focusTrailAfterTabs(steps = 10)

            assertNoFocusLoss(trail, "the task detail")

            assertTrue(
                trail.contains(TestTags.NAV_MENU_BUTTON),
                "the tab key reaches the shell's menu button; the trail was $trail",
            )
            assertTrue(
                trail.contains(TestTags.TOP_BAR_BACK_BUTTON),
                "the tab key reaches the screen's back button; the trail was $trail",
            )
            assertTrue(
                trail.contains(TestTags.TASK_EDITOR_AI_BUTTON),
                "the tab key reaches the editor's AI button; the trail was $trail",
            )
            assertTrue(
                trail.contains(TestTags.TASK_EDITOR_MORE_MENU),
                "the tab key reaches the editor's overflow menu; the trail was $trail",
            )
        }

    @Test
    fun `the traversal skips a disabled control and does not reach behind the modal`() =
        runDesktopAppTest {
            tapTab(DesktopShell.SEARCH)
            awaitTag(TestTags.SEARCH_INPUT)

            // An empty query opens the save dialog with an empty name, and the
            // confirm button is disabled while the name is blank. A disabled
            // control is not a place the focus can go.
            clickTag(TestTags.SavedSearches.SAVE_CHIP)
            awaitTag(TestTags.SavedSearches.SAVE_DIALOG_NAME)

            // The confirm button is out of the set: while the name is blank it is
            // disabled, so the focus must not go there.
            val reachable = DIALOG_CONTROLS - TestTags.SavedSearches.SAVE_DIALOG_CONFIRM

            pressTab()
            assertEquals(
                TestTags.SavedSearches.SAVE_DIALOG_NAME,
                focusedTag(),
                "the first Tab key moves the focus into the dialog",
            )
            assertFocusIsInDialog(reachable, "the focus is in the dialog")

            pressTab()
            assertEquals(
                TestTags.SavedSearches.SAVE_DIALOG_CANCEL,
                focusedTag(),
                "the traversal skips the disabled confirm button and reaches the cancel button",
            )
            assertFocusIsInDialog(reachable, "the focus is in the dialog")

            // The screen behind the modal is not a place the focus can go either:
            // the walk wraps inside the dialog rather than reaching out of it —
            // forwards, and then backwards.
            pressTab()
            assertEquals(
                TestTags.SavedSearches.SAVE_DIALOG_NAME,
                focusedTag(),
                "the walk wraps back to the name field, inside the dialog",
            )
            assertFocusIsInDialog(reachable, "the focus is in the dialog")

            pressShiftTab()
            assertEquals(
                TestTags.SavedSearches.SAVE_DIALOG_CANCEL,
                focusedTag(),
                "the walk backwards stays inside the dialog too",
            )
            assertFocusIsInDialog(reachable, "the focus is in the dialog")

            pressShiftTab()
            assertEquals(
                TestTags.SavedSearches.SAVE_DIALOG_NAME,
                focusedTag(),
                "the walk backwards reaches the name field, skipping the disabled button",
            )
            assertFocusIsInDialog(reachable, "the focus is in the dialog")
        }

    @Test
    fun `the settings screen does not trap the focus`() =
        runDesktopAppTest {
            tapTab("Settings")

            val trail = focusTrailAfterTabs(steps = 12)

            assertNoFocusLoss(trail, "the settings screen")

            // A form that traps the focus visits the same node over and over; a form
            // that traverses visits several. The count is what is being asserted,
            // not the order — the order belongs to the screen, not to this test.
            assertTrue(
                trail.distinct().size >= 3,
                "the tab key moves between several controls on the settings screen; the trail was $trail",
            )
        }

    @Test
    fun `the save dialog takes the focus in and does not give it back`() =
        runDesktopAppTest {
            tapTab(DesktopShell.SEARCH)
            awaitTag(TestTags.SEARCH_INPUT)
            typeIntoTag(TestTags.SEARCH_INPUT, "milk")
            clickTag(TestTags.SavedSearches.SAVE_CHIP)
            awaitTag(TestTags.SavedSearches.SAVE_DIALOG_NAME)

            // The dialog opens without a control of its own holding the focus — the
            // person who opened it is still on the screen behind it.
            assertNull(focusedTag(), "the dialog opens without taking the focus")

            pressTab()
            assertEquals(
                TestTags.SavedSearches.SAVE_DIALOG_NAME,
                focusedTag(),
                "the first Tab key moves the focus into the dialog",
            )
            assertFocusIsInDialog(DIALOG_CONTROLS, "the focus is in the dialog")

            pressTab()
            assertEquals(
                TestTags.SavedSearches.SAVE_DIALOG_CONFIRM,
                focusedTag(),
                "the Tab key walks from the name field to the confirm button",
            )
            assertFocusIsInDialog(DIALOG_CONTROLS, "the focus is in the dialog")

            pressTab()
            assertEquals(
                TestTags.SavedSearches.SAVE_DIALOG_CANCEL,
                focusedTag(),
                "the Tab key walks from the confirm button to the cancel button",
            )
            assertFocusIsInDialog(DIALOG_CONTROLS, "the focus is in the dialog")

            // The dialog is a modal: the traversal stays inside it rather than
            // reaching back to the screen behind — forwards, where it wraps, and
            // backwards, where it wraps the other way.
            pressTab()
            assertEquals(
                TestTags.SavedSearches.SAVE_DIALOG_NAME,
                focusedTag(),
                "the walk wraps around the dialog's own controls",
            )
            assertFocusIsInDialog(DIALOG_CONTROLS, "the focus is in the dialog")

            pressShiftTab()
            assertEquals(
                TestTags.SavedSearches.SAVE_DIALOG_CANCEL,
                focusedTag(),
                "the walk backwards stays inside the dialog",
            )
            assertFocusIsInDialog(DIALOG_CONTROLS, "the focus is in the dialog")

            pressShiftTab()
            assertEquals(
                TestTags.SavedSearches.SAVE_DIALOG_CONFIRM,
                focusedTag(),
                "the walk backwards reaches the confirm button",
            )
            assertFocusIsInDialog(DIALOG_CONTROLS, "the focus is in the dialog")

            pressShiftTab()
            assertEquals(
                TestTags.SavedSearches.SAVE_DIALOG_NAME,
                focusedTag(),
                "the walk backwards reaches the name field",
            )
            assertFocusIsInDialog(DIALOG_CONTROLS, "the focus is in the dialog")

            clickTag(TestTags.SavedSearches.SAVE_DIALOG_CONFIRM)
            awaitTagGone(TestTags.SavedSearches.SAVE_DIALOG_NAME)

            // The measured behaviour, not the hoped-for one: Compose does not hand
            // the focus back to the chip that opened the dialog. That chip is in
            // the window behind the modal, and the modal took the focus with it,
            // so the focus is dropped. The limitation is written down here
            // instead of being papered over with a focus manager of our own.
            assertNull(
                focusedTag(),
                "the closed dialog leaves no focus behind it",
            )

            // What must still hold is that the traversal is not broken by the
            // dialog: the next Tab key walks the focus back into the window, at
            // the top of it — the place the traversal starts from when nothing
            // holds the focus. Without this the assertion above would also be
            // true of an app that had lost the focus altogether.
            pressTab()
            assertEquals(
                TestTags.NAV_MENU_BUTTON,
                focusedTag(),
                "the traversal restarts at the top of the window after the dialog closed",
            )
        }

    /**
     * The dialog's own controls — the only places the focus may be while the
     * modal is up.
     *
     * The screen behind the modal is in the same window, so "the focus is not on
     * the search field" is a much weaker claim than "the focus is in the
     * dialog": the focus could be on the mode switch, on the shell's menu button,
     * on the save chip — on any of them, and the one-element check would still
     * pass. The claim is a membership, and the set is the dialog's own controls.
     */
    private companion object {
        val DIALOG_CONTROLS =
            setOf(
                TestTags.SavedSearches.SAVE_DIALOG_NAME,
                TestTags.SavedSearches.SAVE_DIALOG_CANCEL,
                TestTags.SavedSearches.SAVE_DIALOG_CONFIRM,
            )
    }

    /**
     * Asserts that the focus is on one of the dialog's own controls.
     *
     * The check is a membership and not an equality with one node: the point is
     * that the focus did not leave the modal, and the message says where it did
     * go when it did.
     */
    private fun DesktopComposeUiTest.assertFocusIsInDialog(
        allowed: Set<String>,
        what: String,
    ) {
        val tag = focusedTag()
        assertTrue(
            tag != null && tag in allowed,
            "$what; the focus is on '$tag'",
        )
    }

    /**
     * Asserts that the focus was somewhere after every press of the walk.
     *
     * A walk that lost the focus in the middle and picked it up again would still
     * reach the control the test is about — but it went through a state where
     * nothing held the focus, and a trail that dropped those steps would report a
     * journey the screen never made. So the trail is read whole, and the message
     * says at which step the focus was gone.
     *
     * The trail's first entry is where the focus already was — the starting point,
     * not a step of the walk — so the check is about the states the presses made.
     */
    private fun assertNoFocusLoss(
        trail: List<String?>,
        screen: String,
    ) {
        val lost = trail.withIndex().filter { it.index > 0 && it.value == null }.map { it.index }
        assertTrue(
            lost.isEmpty(),
            "the focus is nowhere on $screen at ${lost.joinToString { it.atStep() }}; " +
                "the trail was $trail",
        )
    }

    /**
     * Where in the trail the focus was gone, and after how many presses.
     */
    private fun Int.atStep(): String {
        val presses = this - 1
        return "trail position $this (after $presses Tab presses)"
    }
}
