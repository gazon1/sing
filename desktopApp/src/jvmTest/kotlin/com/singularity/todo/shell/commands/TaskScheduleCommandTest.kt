package com.singularity.todo.shell.commands

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performClick
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.awaitTagGone
import com.singularity.todo.test.helpers.pressShortcut
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.tapTab
import com.singularity.todo.test.helpers.tasks
import com.singularity.todo.test.helpers.typeIntoTag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.koin.core.Koin
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * The scheduling commands write the day they run on.
 *
 * "Schedule for today" means the day the command runs on, and a task detail
 * that stays open across the local midnight does not have to be recomposed for
 * that to matter: the screen holds the moment it was opened on, and a command
 * that carried a date would carry that day's date with it. The date is read
 * when the command runs, and the clock is the app's own.
 *
 * The claim is read back from the task, not from the screen: "the due date is
 * the day the command ran on" is a statement about the write.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class TaskScheduleCommandTest {
    @Test
    @DisplayName("the command that schedules for today writes the day it runs on")
    fun schedule_today_writes_the_day_the_command_runs_on() {
        val clock = FakeClock(OPENED_AT)
        runDesktopAppTest(clock = clock, overrides = testTimeZoneModule()) { koin ->
            val robot = tasks(koin)
            robot.given(due = OPENED_ON, title = TASK_TITLE)
            openTheTask()

            // The screen stays open across the local midnight. Nothing asks it
            // to recompose, and the date it was opened on is still the date it
            // holds.
            clock.setNow(AFTER_MIDNIGHT)

            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)
            typeIntoTag(TestTags.COMMAND_PALETTE_SEARCH, "Schedule for today")
            pressShortcut(Key.Enter)
            awaitTagGone(TestTags.COMMAND_PALETTE)

            val written = awaitWrittenDueDate(koin, robot.lastTaskId!!)
            assertEquals(
                RAN_ON,
                written?.dueDate,
                "the command wrote the day the screen was opened on, and not the day it ran on",
            )
        }
    }

    @Test
    @DisplayName("the command that schedules for tomorrow writes the day after the one it runs on")
    fun schedule_tomorrow_writes_the_day_after_the_one_it_runs_on() {
        val clock = FakeClock(OPENED_AT)
        runDesktopAppTest(clock = clock, overrides = testTimeZoneModule()) { koin ->
            val robot = tasks(koin)
            robot.given(due = OPENED_ON, title = TASK_TITLE)
            openTheTask()

            clock.setNow(AFTER_MIDNIGHT)

            pressShortcut(Key.P, ctrl = true, shift = true)
            awaitTag(TestTags.COMMAND_PALETTE_SEARCH)
            typeIntoTag(TestTags.COMMAND_PALETTE_SEARCH, "Schedule for tomorrow")
            pressShortcut(Key.Enter)
            awaitTagGone(TestTags.COMMAND_PALETTE)

            val written = awaitWrittenDueDate(koin, robot.lastTaskId!!)
            assertEquals(
                DAY_AFTER_RAN_ON,
                written?.dueDate,
                "the command wrote the day after the day the screen was opened on, and not the day after the day it ran on",
            )
        }
    }

    /** Opens the task whose due date the commands write. */
    private suspend fun DesktopComposeUiTest.openTheTask() {
        tapTab("Today")
        awaitTag(TestTags.taskItem(TASK_TITLE)).performClick()
        awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)
    }

    /**
     * The task as it is written, once the write has landed.
     *
     * The write is asynchronous — the detail writes the task through its own
     * scope — so the wait is a poll for the due date to move. A command that
     * wrote nothing leaves the due date where it was, and the assertion below
     * says so by name. The poll is bounded: a write that never lands fails
     * the test instead of hanging it. It runs on real time, because the
     * harness's own scheduler is virtual and a wait inside it burns its
     * budget without giving the write's dispatcher a chance to run.
     */
    private suspend fun awaitWrittenDueDate(
        koin: Koin,
        taskId: TaskId,
    ): Task? {
        val repository = koin.get<TaskRepository>()
        val written =
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeoutOrNull(10_000) {
                    var task = repository.get(taskId)
                    while (task?.dueDate == OPENED_ON) {
                        delay(50)
                        task = repository.get(taskId)
                    }
                    task
                }
            }
        // A write that never lands is read once more, so that the assertion
        // below names the day that was written and not a timeout.
        return written ?: repository.get(taskId)
    }

    private companion object {
        const val TASK_TITLE = "Scheduled task"

        /** Midday UTC on a Saturday, so no zone that can reach this test empties the Today tab. */
        val OPENED_AT: Instant = Instant.parse("2026-03-14T12:00:00Z")

        /** Past the local midnight of the day the screen was opened on. */
        val AFTER_MIDNIGHT: Instant = Instant.parse("2026-03-15T01:00:00Z")

        /** The date the agenda's Today tab shows when the screen is opened. */
        val OPENED_ON: LocalDate = LocalDate(2026, 3, 14)

        /** The local date of the moment the command runs. */
        val RAN_ON: LocalDate = LocalDate(2026, 3, 15)

        /** The local day after the one the command runs on. */
        val DAY_AFTER_RAN_ON: LocalDate = LocalDate(2026, 3, 16)

        fun testTimeZoneModule() = module { single<TimeZoneProvider> { TestTimeZone } }
    }

    private object TestTimeZone : TimeZoneProvider {
        override fun current(): TimeZone = TimeZone.UTC
    }
}
