package com.singularity.todo.feature.tasks.presentation.components.detail

import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.core.text.OwnedText
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.rememberOverlayState
import com.singularity.todo.feature.tasks.domain.state.TaskEditorSheet
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.assertTextNotExists
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.time.Instant

/**
 * The deadline of a task, as the editor shows it.
 *
 * The chain is the whole point of this test: the model carries the deadline, the
 * editor decides whether the deadline is late, and the row says so in words. A test
 * of the rule alone would pass with the rule never wired to the row, and a test of
 * the row alone would pass with the row deciding for itself.
 *
 * The dates are far enough apart that the time zone of the machine running the test
 * cannot move «today» across either of them.
 */
@Tag("fast")
@OptIn(ExperimentalTestApi::class)
class TaskEditorDeadlineOverdueTest {
    /** A Wednesday, well in the past — earlier than any «today» a time zone can name. */
    private val pastDeadline = LocalDate(2026, 9, 30)

    /** A Thursday, well in the future — later than any «today» a time zone can name. */
    private val futureDeadline = LocalDate(2026, 12, 31)

    @Test
    fun `a deadline that has passed says so in the editor`() =
        runIsolatedComposeTest(width = 360, height = 1600) {
            setContent {
                TaskEditorContent(
                    model = TaskEditorModel(deadline = pastDeadline),
                    titleSource = OwnedText(text = "", revision = 0),
                    descriptionSource = OwnedText(text = "", revision = 0),
                    onTitleChange = {},
                    onDescriptionChange = {},
                    callbacks = callbacks(),
                    now = NOW,
                    sheets = rememberOverlayState<TaskEditorSheet>(),
                )
            }

            assertTagDisplayed(TestTags.TASK_EDITOR_DEADLINE_ROW)
            assertTextDisplayed("Wed, 30 Sep 2026 · Overdue")
        }

    @Test
    fun `a deadline that is still open does not say it has passed`() =
        runIsolatedComposeTest(width = 360, height = 1600) {
            setContent {
                TaskEditorContent(
                    model = TaskEditorModel(deadline = futureDeadline),
                    titleSource = OwnedText(text = "", revision = 0),
                    descriptionSource = OwnedText(text = "", revision = 0),
                    onTitleChange = {},
                    onDescriptionChange = {},
                    callbacks = callbacks(),
                    now = NOW,
                    sheets = rememberOverlayState<TaskEditorSheet>(),
                )
            }

            assertTagDisplayed(TestTags.TASK_EDITOR_DEADLINE_ROW)
            assertTextDisplayed("Thu, 31 Dec 2026")
            assertTextNotExists("Thu, 31 Dec 2026 · Overdue")
        }

    private fun callbacks() =
        TaskEditorCallbacks(
            onBack = {},
            onCheckToggle = null,
            startDate = null,
            project = null,
            tags = null,
            recurrence = null,
            pin = null,
            dependencies = null,
            checklist = null,
            attachments = null,
            estimate = null,
            onTimeEntryAdd = null,
            onTimeEntrySave = null,
            deadline = DeadlineRowCallbacks(onClick = {}, onClear = {}),
        )

    private companion object {
        /** Noon: no time zone of the machine can push this date to another day. */
        val NOW: Instant = Instant.parse("2026-10-05T12:00:00Z")
    }
}
