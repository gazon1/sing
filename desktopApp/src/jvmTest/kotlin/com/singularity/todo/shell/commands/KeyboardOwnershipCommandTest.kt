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
import com.singularity.todo.test.helpers.assertTagFocused
import com.singularity.todo.test.helpers.assertTagNotExists
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.clickTagScrolled
import com.singularity.todo.test.helpers.pressShortcut
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.scrollToTag
import com.singularity.todo.test.helpers.submitTag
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
import kotlin.test.assertFalse
import kotlin.time.Instant

/**
 * The keys a field keeps.
 *
 * A field that holds the focus owns the keyboard, and the window stands down
 * while it does: a shortcut that fired anyway would take the keystroke away
 * from the person typing. `Ctrl+Backspace` is the delete-the-task command on
 * the window, so a field that did not say it owns the keyboard would lose the
 * task the person was writing a checklist item for.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class KeyboardOwnershipCommandTest {
    @Test
    @DisplayName("the task survives the delete shortcut pressed into a field of the task screen")
    fun the_task_survives_the_delete_shortcut_pressed_into_a_field() =
        runDesktopAppTest(clock = TEST_CLOCK, overrides = testTimeZoneModule()) { koin ->
            val taskId = seedTask(koin)
            tapTab("Today")
            awaitTag(TestTags.taskItem(TASK_TITLE)).performClick()
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)

            // The checklist opens on a tap of its header, and the way to write
            // into it is a field — a field that owns the keyboard.
            clickTagScrolled(TestTags.TASK_CHECKLIST_SECTION)
            awaitTag(TestTags.CHECKLIST_INLINE_ADD_INPUT)
            scrollToTag(TestTags.CHECKLIST_INLINE_ADD_INPUT)
            typeIntoTag(TestTags.CHECKLIST_INLINE_ADD_INPUT, "Milk")
            assertTagFocused(TestTags.CHECKLIST_INLINE_ADD_INPUT)

            pressShortcut(Key.Backspace, ctrl = true)

            assertFalse(
                koin.get<TaskRepository>().get(taskId)?.isTrashed == true,
                "the delete command ran while the field had the keyboard: the person " +
                    "was typing a checklist item, and the task went away instead",
            )
        }

    @Test
    @DisplayName("the search shortcut pressed into the title of a note does not open the search")
    fun the_search_shortcut_pressed_into_the_title_of_a_note_does_not_open_the_search() =
        runDesktopAppTest {
            tapTab("Notes")

            // The quick-add creates the note and opens the editor for it.
            typeIntoTag(TestTags.NOTES_QUICK_ADD_INPUT, "Groceries")
            submitTag(TestTags.NOTES_QUICK_ADD_INPUT)

            // The title of the note is a field of the screen: it owns the
            // keyboard while the caret is in it, exactly as the field of the
            // task screen does.
            awaitTag(TestTags.NOTE_EDITOR_TITLE_INPUT).performClick()
            assertTagFocused(TestTags.NOTE_EDITOR_TITLE_INPUT)

            pressShortcut(Key.F, ctrl = true)

            assertTagNotExists(
                TestTags.SEARCH_INPUT,
            )
        }

    private suspend fun DesktopComposeUiTest.seedTask(koin: Koin) =
        requireNotNull(
            tasks(koin)
                .given(due = TODAY, title = TASK_TITLE)
                .lastTaskId,
        )

    private companion object {
        const val TASK_TITLE = "Owned task"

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
