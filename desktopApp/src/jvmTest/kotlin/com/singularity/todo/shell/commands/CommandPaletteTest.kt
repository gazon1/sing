package com.singularity.todo.shell.commands

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performClick
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.platform.todayAt
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.helpers.assertTagExists
import com.singularity.todo.test.helpers.assertTagFocused
import com.singularity.todo.test.helpers.assertTagNotExists
import com.singularity.todo.test.helpers.assertTagTextEquals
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The command palette, driven by real key events.
 *
 * The palette is the second half of the command model: the shortcut asks for a
 * command, the palette asks for a command too, and both go through the same
 * dispatcher. What these tests prove is the *behaviour* of the palette — it
 * opens, it searches, it navigates, it runs, it closes, and it gives the focus
 * back — and that the shortcut and the palette reach the same screen.
 *
 * Every key here is a real key event: the harness dispatches it to the node
 * that holds the focus, so a shortcut that is never delivered is a shortcut
 * that never fires, and the test says so.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class CommandPaletteTest {
    @Test
    @DisplayName("the shortcut opens the palette, and the palette lists the app's commands")
    fun the_shortcut_opens_the_palette() =
        runDesktopAppTest {
            pressShortcut(Key.P, ctrl = true, shift = true)

            awaitTag(TestTags.COMMAND_PALETTE)
            assertTagExists(TestTags.commandPaletteRow("palette.open"))
            assertTagExists(TestTags.commandPaletteRow("task.create"))
            assertTagExists(TestTags.commandPaletteRow("search.open"))
            assertTagExists(TestTags.commandPaletteRow("settings.open"))
        }

    @Test
    @DisplayName("the palette finds a command by a word its title does not carry")
    fun the_palette_filters_the_commands() =
        runDesktopAppTest {
            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)

            typeIntoTag(TestTags.COMMAND_PALETTE_SEARCH, "find")

            assertTagExists(TestTags.commandPaletteRow("search.open"))
            assertTagNotExists(TestTags.commandPaletteRow("settings.open"))
        }

    @Test
    @DisplayName("a query nothing matches leaves the palette with an empty state")
    fun the_palette_says_when_nothing_matches() =
        runDesktopAppTest {
            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)

            typeIntoTag(TestTags.COMMAND_PALETTE_SEARCH, "qqqqzzz")

            awaitTag(TestTags.COMMAND_PALETTE_EMPTY)
        }

    @Test
    @DisplayName("Escape closes the palette")
    fun escape_closes_the_palette() =
        runDesktopAppTest {
            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE)

            pressShortcut(Key.Escape)

            awaitTagGone(TestTags.COMMAND_PALETTE)
        }

    @Test
    @DisplayName("the focus goes into the search field, and stays there while the query is typed")
    fun the_focus_enters_the_search_field_once() =
        runDesktopAppTest {
            pressShortcut(Key.P, ctrl = true, shift = true)

            assertTagFocused(TestTags.COMMAND_PALETTE_SEARCH)

            typeIntoTag(TestTags.COMMAND_PALETTE_SEARCH, "new")

            // The palette asks for the focus once, when it appears. A palette
            // that took the focus back on every keystroke would fight the
            // person who moved it.
            assertTagFocused(TestTags.COMMAND_PALETTE_SEARCH)
        }

    @Test
    @DisplayName("Enter runs the highlighted command, and the palette closes")
    fun enter_runs_the_highlighted_command() =
        runDesktopAppTest {
            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)

            typeIntoTag(TestTags.COMMAND_PALETTE_SEARCH, "new task")
            pressShortcut(Key.Enter)

            awaitTagGone(TestTags.COMMAND_PALETTE)
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)
        }

    @Test
    @DisplayName("the shortcut and the palette reach the same screen")
    fun the_shortcut_and_the_palette_reach_the_same_screen() =
        runDesktopAppTest {
            pressShortcut(Key.F, ctrl = true)
            awaitTag(TestTags.SEARCH_INPUT)

            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)
            typeIntoTag(TestTags.COMMAND_PALETTE_SEARCH, "find")
            pressShortcut(Key.Enter)

            awaitTagGone(TestTags.COMMAND_PALETTE)
            awaitTag(TestTags.SEARCH_INPUT)
        }

    @Test
    @DisplayName("the chord and the row of the palette run the same command")
    fun the_chord_and_the_row_of_the_palette_run_the_same_command() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            val taskId = seedTask(koin)
            tapTab("Today")
            awaitTag(TestTags.taskItem(TASK_TITLE)).performClick()
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)

            // The row of the palette: the command of the task on screen, run
            // by the list of commands.
            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE)
            awaitTag(TestTags.commandPaletteRow("task.toggleComplete")).performClick()
            awaitTagGone(TestTags.COMMAND_PALETTE)

            awaitTag(TestTags.TASK_DETAIL_COMPLETED_LABEL)
            assertNotNull(
                koin.get<TaskRepository>().get(taskId)?.completedAt,
                "the row of the palette did not run the command",
            )

            // The chord: the same command, run by the keyboard. One command,
            // two invocation surfaces, one dispatcher.
            pressShortcut(Key.Enter, ctrl = true)

            awaitTagGone(TestTags.TASK_DETAIL_COMPLETED_LABEL)
            assertNull(
                koin.get<TaskRepository>().get(taskId)?.completedAt,
                "the chord did not run the same command the row of the palette ran",
            )
        }

    @Test
    @DisplayName("the task commands are offered only when a task is on screen")
    fun the_task_commands_need_a_task() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE)
            assertTagNotExists(TestTags.commandPaletteRow("task.toggleComplete"))
            pressShortcut(Key.Escape)
            awaitTagGone(TestTags.COMMAND_PALETTE)

            seedTask(koin)
            tapTab("Today")
            awaitTag(TestTags.taskItem(TASK_TITLE)).performClick()
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)

            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE)
            assertTagExists(TestTags.commandPaletteRow("task.toggleComplete"))
            assertTagExists(TestTags.commandPaletteRow("task.delete"))
        }

    @Test
    @DisplayName("a shortcut is ignored while the title field owns the keyboard")
    fun a_shortcut_is_ignored_while_a_field_owns_the_keyboard() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            val taskId = seedTask(koin)
            tapTab("Today")
            awaitTag(TestTags.taskItem(TASK_TITLE)).performClick()
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)

            // The title is text until it is tapped: the tap is what opens the
            // field, and the field is what owns the keyboard afterwards.
            tapTaskTitle()
            assertTagFocused(TestTags.TASK_EDITOR_TITLE_INPUT)

            pressShortcut(Key.Enter, ctrl = true)

            // The screen does not say the task is done: the command never ran.
            awaitTagGone(TestTags.TASK_DETAIL_COMPLETED_LABEL)

            assertNull(
                koin.get<TaskRepository>().get(taskId)?.completedAt,
                "the shortcut ran while the title field had the keyboard: a command " +
                    "that fires while the person is typing takes the keystroke away",
            )
        }

    @Test
    @DisplayName("the shortcut completes the task when no field owns the keyboard")
    fun the_shortcut_completes_the_task() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            val taskId = seedTask(koin)
            tapTab("Today")
            awaitTag(TestTags.taskItem(TASK_TITLE)).performClick()
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)

            pressShortcut(Key.Enter, ctrl = true)

            // The write is asynchronous, so the screen is what is waited for: it
            // draws the completion date once the write has landed.
            awaitTag(TestTags.TASK_DETAIL_COMPLETED_LABEL)

            val completed = koin.get<TaskRepository>().get(taskId)?.completedAt
            assertNotNull(completed, "the shortcut did not complete the task")
        }

    @Test
    @DisplayName("the screen under the palette does not answer the click")
    fun the_screen_under_the_palette_does_not_answer_the_click() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            val taskId = seedTask(koin)
            tapTab("Today")
            val checkbox = awaitTag(TestTags.taskCheckbox(TASK_TITLE))

            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE)

            // The click is a real mouse event, and it lands on the screen that
            // is under the palette: the checkbox sits to the left of the
            // palette's own panel, so the click reaches the screen and not the
            // palette. The palette is an overlay: the screen underneath it is
            // not a target while it is open, and a click that completed a task
            // behind the palette would be a click the person never aimed at
            // that task.
            checkbox.performClick()
            waitForIdle()

            assertNull(
                koin.get<TaskRepository>().get(taskId)?.completedAt,
                "the screen under the palette answered the click: the palette is an " +
                    "overlay, and the screen under it is not a target while it is open",
            )
            awaitTagGone(TestTags.COMMAND_PALETTE)
        }

    @Test
    @DisplayName("a click on a row of the palette runs the command")
    fun a_click_on_a_row_runs_the_command() =
        runDesktopAppTest {
            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE)

            awaitTag(TestTags.commandPaletteRow("task.create")).performClick()

            awaitTagGone(TestTags.COMMAND_PALETTE)
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)
        }

    @Test
    @DisplayName("a click on the screen under the palette closes the palette")
    fun a_click_outside_the_palette_closes_it() =
        runDesktopAppTest {
            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE)

            // The menu button is in the top bar, above the palette's panel:
            // the click lands on the scrim, and the scrim closes the palette.
            awaitTag(TestTags.NAV_MENU_BUTTON).performClick()

            awaitTagGone(TestTags.COMMAND_PALETTE)
        }

    @Test
    @DisplayName("the arrow moves the highlight, and Enter runs the command it is on")
    fun the_arrow_moves_the_highlight() =
        runDesktopAppTest {
            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)

            // The highlight starts on the first command of the context — the
            // palette itself. The arrow moves it down one row, and Enter runs
            // the command the highlight is on: the row below, not the row the
            // palette opened on. A palette that always ran the first command
            // would make the arrow a decoration.
            pressShortcut(Key.DirectionDown)
            pressShortcut(Key.Enter)

            awaitTagGone(TestTags.COMMAND_PALETTE)
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)
        }

    @Test
    @DisplayName("the delete command deletes the task and offers the undo")
    fun the_delete_command_keeps_the_undo_offer() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            val taskId = seedTask(koin)
            tapTab("Today")
            awaitTag(TestTags.taskItem(TASK_TITLE)).performClick()
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)

            pressShortcut(Key.Backspace, ctrl = true)

            // The destructive command goes through the same flow the menu row
            // goes through, so the way back comes with it: the offer is the
            // undo, and a command that deleted without it would be a command
            // with no way back.
            awaitTag(TestTags.SNACKBAR_MESSAGE)
            assertTagTextEquals(TestTags.SNACKBAR_MESSAGE, DELETED_OFFER)
            awaitTag(TestTags.SNACKBAR_ACTION)
            assertTrue(
                koin.get<TaskRepository>().get(taskId)?.isTrashed == true,
                "the delete command did not delete the task: the shortcut went nowhere",
            )
        }

    private suspend fun DesktopComposeUiTest.seedTask(koin: Koin) =
        requireNotNull(
            tasks(koin)
                .given(due = TODAY, title = TASK_TITLE)
                .lastTaskId,
        )

    private companion object {
        const val TASK_TITLE = "Palette task"

        /**
         * The offer the delete publishes.
         *
         * A literal in the task detail, not a resource, so the test reads the
         * same thing the person reads; the same literal is asserted by the
         * overflow menu's own test.
         */
        const val DELETED_OFFER = "Task deleted"

        /**
         * Midday UTC on a Saturday, so no zone that can reach this test rolls the
         * date across midnight and empties the Today tab.
         */
        val TEST_CLOCK = FakeClock(Instant.parse("2026-03-14T12:00:00Z"))

        /** The date the agenda's Today tab shows. */
        val TODAY: LocalDate = todayAt(TEST_CLOCK, TimeZone.UTC)

        fun testTimeZoneModule() = module { single<TimeZoneProvider> { TestTimeZone } }
    }

    private object TestTimeZone : TimeZoneProvider {
        override fun current(): TimeZone = TimeZone.UTC
    }
}
