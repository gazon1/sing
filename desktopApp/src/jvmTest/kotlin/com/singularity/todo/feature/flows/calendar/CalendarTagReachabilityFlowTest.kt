package com.singularity.todo.feature.flows.calendar

import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.helpers.assertTagInMergedTree
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.tapTab
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.time.Instant

/**
 * The calendar tags the Maestro flows address must exist in the **merged**
 * semantics tree.
 *
 * Maestro drives the app through the accessibility tree, so a tag that only
 * exists in the unmerged tree is a tag no flow can use. The calendar's flows
 * (`Maestro/flows/calendar/`) address the view-mode control, the weekday
 * headers, the day cells, the mini-calendar's controls and the month title;
 * each of them is asserted here on the screen where it is used.
 *
 * The dropdown's items and the mini-calendar's panel only exist once they are
 * opened, so the flow opens them before asserting — a tag that is not rendered
 * is not a tag that can be reached.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class CalendarTagReachabilityFlowTest {
    @Test
    fun `the month view's controls are addressable in the merged tree`() =
        runDesktopAppTest(clock = CLOCK, checkA11y = true) {
            tapTab("Calendar")

            assertTagInMergedTree(TestTags.CALENDAR_VIEW_MODE_TRIGGER, "calendar")
            assertTagInMergedTree(TestTags.CALENDAR_MONTH_TITLE, "calendar")
            assertTagInMergedTree(TestTags.CALENDAR_WEEKDAY_MON, "calendar")
            assertTagInMergedTree(TestTags.CALENDAR_WEEKDAY_SUN, "calendar")
            assertTagInMergedTree(TestTags.calendarDay(TODAY.toString()), "calendar")
            assertTagInMergedTree(TestTags.CALENDAR_MINI_TOGGLE, "calendar")
        }

    @Test
    fun `the view-mode options are addressable once the dropdown is open`() =
        runDesktopAppTest(clock = CLOCK, checkA11y = true) {
            tapTab("Calendar")
            // The selected mode's tag lives on the dropdown itself: the trigger
            // is a clickable, and a clickable merges its descendants — a tag
            // below it is in the tree but not in the merged one.
            assertTagInMergedTree(TestTags.calendarViewModeSelected("month"), "calendar view mode")
            clickTag(TestTags.CALENDAR_VIEW_MODE_TRIGGER)

            assertTagInMergedTree(TestTags.calendarViewMode("month"), "calendar view mode")
            assertTagInMergedTree(TestTags.calendarViewMode("week"), "calendar view mode")
            assertTagInMergedTree(TestTags.calendarViewMode("day"), "calendar view mode")
            assertTagInMergedTree(TestTags.calendarViewMode("four_days"), "calendar view mode")
        }

    @Test
    fun `the mini calendar's controls are addressable once it is open`() =
        runDesktopAppTest(clock = CLOCK, checkA11y = true) {
            tapTab("Calendar")
            clickTag(TestTags.CALENDAR_MINI_TOGGLE)

            assertTagInMergedTree(TestTags.CALENDAR_MINI_PANEL, "calendar mini panel")
            assertTagInMergedTree(TestTags.CALENDAR_MINI_CLOSE, "calendar mini panel")
            assertTagInMergedTree(TestTags.calendarMiniDay(TODAY.toString()), "calendar mini panel")
        }

    private companion object {
        val FIXED_NOW: Instant = Instant.parse("2026-09-16T10:00:00Z")
        val CLOCK: FakeClock = FakeClock(FIXED_NOW)
        val TODAY: LocalDate = LocalDate(2026, 9, 16)
    }
}
