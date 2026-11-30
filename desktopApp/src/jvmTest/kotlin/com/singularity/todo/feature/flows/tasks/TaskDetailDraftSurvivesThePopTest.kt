package com.singularity.todo.feature.flows.tasks

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performClick
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.tasks.domain.model.TaskContextDeps
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.clickScreenBack
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.tapTab
import com.singularity.todo.test.helpers.tapTaskTitle
import com.singularity.todo.test.helpers.tasks
import com.singularity.todo.test.helpers.typeIntoTag
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.time.Instant

/**
 * The title a person typed has to be on disk when the detail is popped (#3298).
 *
 * ## Why this test and not only the unit test
 *
 * The unit test around the entry's disposal (`DraftSurvivesThePopTest`) drives the
 * slot directly: it asks for the flush and closes the scope by hand. That proves the
 * write lands, but it never touches the path production takes — the composition's
 * disposal, which is what asks for the write in the first place.
 *
 * So this test drives the production path: the detail is on screen, the title is
 * typed, and the screen's own back arrow pops the entry. The composition is
 * disposed, the disposal asks for the write, and the write lands.
 *
 * ## Why the debounce is given an hour
 *
 * A draft is written twice: by the debounce that follows a keystroke, and by the
 * flush the disposal asks for. A test that wants to know *which* of the two wrote
 * the title cannot let both of them run — and the debounce is the one that would
 * win the race on a slow machine.
 *
 * So the debounce is given an hour here: it cannot fire while the test runs, and
 * the only writer left is the one the pop asks for. If the disposal did not ask for
 * it, the title would not be on disk at all.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class TaskDetailDraftSurvivesThePopTest {
    @Test
    fun the_pop_writes_the_title_that_was_typed() =
        runDesktopAppTest(
            clock = CLOCK,
            overrides =
                module {
                    single<TaskContextDeps> { TaskContextDeps(clock = get(), debounceMs = NO_DEBOUNCE) }
                },
        ) { koin ->
            tasks(koin).given(due = TODAY, title = ORIGINAL)

            tapTab("Today")
            awaitTag(TestTags.taskItem(ORIGINAL)).performClick()
            awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT)

            // The title is a text until it is tapped: the tap opens the field.
            tapTaskTitle()
            typeIntoTag(TestTags.TASK_EDITOR_TITLE_INPUT, EDITED)

            // The screen's own back arrow — the pop the disposal belongs to.
            clickScreenBack()

            // The agenda is back, and its row carries the title that was typed:
            // the write the disposal asked for has landed.
            awaitTag(TestTags.taskItem(EDITED))
        }

    private companion object {
        /** Mid-month, so no assertion in this file straddles a boundary. */
        val FIXED_NOW: Instant = Instant.parse("2026-09-16T10:00:00Z")
        val CLOCK: FakeClock = FakeClock(FIXED_NOW)
        val TODAY: LocalDate = LocalDate(2026, 9, 16)

        /** The title the task was seeded with. */
        const val ORIGINAL = "Original"

        /** The title the person typed. */
        const val EDITED = "Edited"

        /**
         * A debounce long enough that it cannot fire while the test runs.
         *
         * An hour, not a second: the test's own steps — the tap that opens the field,
         * the typing, the pop — are what the window has to outlast, and a slow
         * machine must not be able to spend it.
         */
        const val NO_DEBOUNCE = 3_600_000L
    }
}
