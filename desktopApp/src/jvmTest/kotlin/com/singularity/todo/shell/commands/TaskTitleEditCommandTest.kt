package com.singularity.todo.shell.commands

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performClick
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.platform.todayAt
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.helpers.assertTagFocused
import com.singularity.todo.test.helpers.assertTagNotEditable
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.awaitTagGone
import com.singularity.todo.test.helpers.pressShortcut
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.tapTab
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
 * The keyboard's way of editing the task that is on screen.
 *
 * The title is text until it is tapped, and the tap is what turns it into a
 * field. Without a keyboard route, a person who works from the keyboard could
 * not edit the title of the task they are looking at at all — the acceptance
 * criterion of #3951 asks for the open/edit action to be keyboard-accessible,
 * and a title that can only be opened by a tap is not.
 *
 * There are two doors into the same room: the shortcut on the window, and the
 * command in the palette. Both must leave the caret in the field — the second
 * one by not handing the focus back to the control the palette was opened
 * from.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class TaskTitleEditCommandTest {
    @Test
    @DisplayName("the shortcut turns the title of the task on screen into a field")
    fun the_shortcut_opens_the_title() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            openTask(koin)

            // The title is text: the field is not there yet.
            assertTagNotEditable(TestTags.TASK_EDITOR_TITLE_INPUT)

            pressShortcut(Key.E, ctrl = true)

            // The command did the same thing the tap does: the title became a
            // field, and the caret is in it.
            assertTagFocused(TestTags.TASK_EDITOR_TITLE_INPUT)
        }

    @Test
    @DisplayName("the palette turns the title into a field and keeps the caret there")
    fun the_palette_opens_the_title_and_keeps_the_caret() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            openTask(koin)

            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)
            typeIntoTag(TestTags.COMMAND_PALETTE_SEARCH, "edit")
            pressShortcut(Key.Enter)

            awaitTagGone(TestTags.COMMAND_PALETTE)
            // The command took the focus for itself, so the palette handed
            // nothing back: the caret belongs to the field the command
            // opened, and not to the title text the palette was opened over.
            assertTagFocused(TestTags.TASK_EDITOR_TITLE_INPUT)
        }

    /** Opens the task whose title the commands edit. */
    private suspend fun DesktopComposeUiTest.openTask(koin: Koin) {
        requireNotNull(tasks(koin).given(due = TODAY, title = TASK_TITLE).lastTaskId)
        tapTab("Today")
        awaitTag(TestTags.taskItem(TASK_TITLE)).performClick()
        awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)
    }

    private companion object {
        const val TASK_TITLE = "Editable task"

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
