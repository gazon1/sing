@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.focus

import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.test.helpers.DesktopShell
import com.singularity.todo.test.helpers.assertTagFocused
import com.singularity.todo.test.helpers.assertTagNotEditable
import com.singularity.todo.test.helpers.assertTagNotFocused
import com.singularity.todo.test.helpers.assertTagTextEquals
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.clickContentDescription
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.tapTab
import com.singularity.todo.test.helpers.tasks
import com.singularity.todo.test.helpers.typeIntoTag
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import kotlin.test.Test

/**
 * Who takes the focus when a screen opens — and who never does.
 *
 * The policy this pins down is small on purpose. A screen whose immediate purpose
 * is text entry takes the focus, once, when the field appears: the person who opened
 * it came to type, and a tap on the field is a tap between them and the thing they
 * came to do. A screen that is not about text entry does not take the focus at all —
 * a detail screen that grabs the keyboard costs the person the screen they came for.
 *
 * And the focus is taken **once**. A screen that pulls the focus back after the
 * person has moved it is a screen that fights the person typing in it: every
 * recomposition would yank the cursor back to the beginning of the field.
 *
 * The focus is read from the field's `Focused` semantics — the same thing the IME
 * reacts to — and the typing is done with real key events, so a test that passed
 * while the keyboard stayed closed would be testing nothing.
 */
@Tag("slow")
@Tag("slow:compose")
class PrimaryInputFocusPolicyTest {
    @Test
    fun `the search screen puts the focus in the field it was opened for`() =
        runDesktopAppTest {
            tapTab(DesktopShell.SEARCH)
            awaitTag(TestTags.SEARCH_INPUT)

            assertTagFocused(TestTags.SEARCH_INPUT)

            typeIntoTag(TestTags.SEARCH_INPUT, "milk")
            assertTagTextEquals(TestTags.SEARCH_INPUT, "milk")
        }

    @Test
    fun `the capture screen puts the focus in the title`() =
        runDesktopAppTest {
            clickContentDescription(DesktopShell.FAB_ADD_TASK)
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)

            assertTagFocused(TestTags.TASK_EDITOR_TITLE_INPUT)

            typeIntoTag(TestTags.TASK_EDITOR_TITLE_INPUT, "Buy milk")
            assertTagTextEquals(TestTags.TASK_EDITOR_TITLE_INPUT, "Buy milk")
        }

    @Test
    fun `the task detail takes no focus and does not open the editor`() =
        runDesktopAppTest { koin ->
            tasks(koin).given(due = LocalDate(2026, 12, 24), title = "Buy milk")
            tasks(koin).open("Buy milk")
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)

            assertTagNotFocused(TestTags.TASK_EDITOR_TITLE_INPUT)
            // The title is text until it is tapped; a field would mean the screen
            // had opened the editor by itself.
            assertTagNotEditable(TestTags.TASK_EDITOR_TITLE_INPUT)
        }

    @Test
    fun `the notes list takes no focus`() =
        runDesktopAppTest {
            tapTab("Notes")
            awaitTag(TestTags.NOTES_SEARCH_INPUT)
            awaitTag(TestTags.NOTES_QUICK_ADD_INPUT)

            // The notes list is a browse screen with two inputs competing for the
            // same first keystroke — a search field and a quick-add row. Neither
            // wins by default: the person who opened the list came to read it.
            //
            // The idle comes before the assertions: a focus request is applied a
            // frame after the field appears, and a negative assertion that runs
            // before that frame would pass on a screen that *does* take the
            // focus. Both fields are checked — the screen has two of them, and
            // one of them taking the focus is one of them taking the focus.
            waitForIdle()
            assertTagNotFocused(TestTags.NOTES_SEARCH_INPUT)
            assertTagNotFocused(TestTags.NOTES_QUICK_ADD_INPUT)

            // The absence of the focus is a decision, not a broken widget: a click
            // puts the focus in the search field, and the field is a field.
            clickTag(TestTags.NOTES_SEARCH_INPUT)
            assertTagFocused(TestTags.NOTES_SEARCH_INPUT)
        }

    @Test
    fun `the focus is not taken back once the person has moved it`() =
        runDesktopAppTest {
            clickContentDescription(DesktopShell.FAB_ADD_TASK)
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)
            assertTagFocused(TestTags.TASK_EDITOR_TITLE_INPUT)

            // The person moves to the description and types there. The typing is a
            // recomposition of the screen — the very thing that would re-run a
            // focus request that was not guarded against it.
            awaitTag(TestTags.TASK_EDITOR_DESCRIPTION_INPUT)
            clickTag(TestTags.TASK_EDITOR_DESCRIPTION_INPUT)
            typeIntoTag(TestTags.TASK_EDITOR_DESCRIPTION_INPUT, "Two litres")

            assertTagFocused(TestTags.TASK_EDITOR_DESCRIPTION_INPUT)
            assertTagNotFocused(TestTags.TASK_EDITOR_TITLE_INPUT)
        }
}
