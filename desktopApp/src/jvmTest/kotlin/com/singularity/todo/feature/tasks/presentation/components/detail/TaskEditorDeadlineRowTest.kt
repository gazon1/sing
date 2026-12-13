package com.singularity.todo.feature.tasks.presentation.components.detail

import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.core.ui.components.DateLabels
import com.singularity.todo.core.ui.components.rememberDateLabels
import com.singularity.todo.feature.tasks.domain.logic.TaskComputed
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import java.util.Locale
import kotlin.test.Test

/**
 * The deadline row of the task detail.
 *
 * The overdue word is part of the label and not a colour, because a colour is
 * not a fact a screen reader reads out. And a task that is already done is
 * never overdue — the row of a finished task says when the deadline was, not
 * that it was missed.
 *
 * The language is the test's own decision: the mount asks for [Locale.ENGLISH], so
 * what the row shows does not depend on the machine that runs the test. The *date* is
 * not written out here at all — it comes from the app's own date formatter, so the
 * expectation is the app's rule applied to the day the test picked, and not a second
 * hand-written copy of that rule.
 */
@Tag("fast")
@OptIn(ExperimentalTestApi::class)
class TaskEditorDeadlineRowTest {
    /** A Wednesday: the label names the weekday. */
    private val yesterday = LocalDate(2026, 9, 30)

    @Test
    fun `an overdue deadline says so in words`() =
        runIsolatedComposeTest(width = 360, height = 800, locale = Locale.ENGLISH) {
            var labels: DateLabels? = null
            setContent {
                labels = rememberDateLabels()
                TaskEditorDeadlineRow(
                    deadline = yesterday,
                    isOverdue = true,
                    onDeadlineClick = {},
                    onDeadlineClear = {},
                )
            }
            waitForIdle()

            assertTextDisplayed("${dateLabel(labels, yesterday)} · $OVERDUE_WORD")
        }

    @Test
    fun `the deadline of a finished task is not overdue`() =
        runIsolatedComposeTest(width = 360, height = 800, locale = Locale.ENGLISH) {
            var labels: DateLabels? = null
            setContent {
                labels = rememberDateLabels()
                TaskEditorDeadlineRow(
                    deadline = yesterday,
                    // The value the model computes for a completed task.
                    isOverdue =
                        TaskComputed.isDeadlineOverdue(
                            deadline = yesterday,
                            today = LocalDate(2026, 10, 1),
                            isCompleted = true,
                        ),
                    onDeadlineClick = {},
                    onDeadlineClear = {},
                )
            }
            waitForIdle()

            // The date and nothing else: the work is finished, so the deadline
            // cannot have been missed.
            assertTextDisplayed(dateLabel(labels, yesterday))
        }

    /** The label the app's own bundle gives [date]. */
    private fun dateLabel(
        labels: DateLabels?,
        date: LocalDate,
    ): String = labels?.dueDate(date) ?: error("the date labels were not read")

    private companion object {
        /**
         * The English word the bundle uses for a deadline that has passed.
         *
         * The bundle is the app's, and the mount reads it in English — so this is the
         * word a person sees, not a description of it.
         */
        const val OVERDUE_WORD = "Overdue"
    }
}
