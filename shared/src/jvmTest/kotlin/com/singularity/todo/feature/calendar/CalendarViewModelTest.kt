@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.calendar

import co.touchlab.kermit.Logger
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.draft.FakeDraftStore
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.calendar.domain.model.CalendarViewMode
import com.singularity.todo.feature.calendar.domain.state.CalendarIntent
import com.singularity.todo.feature.calendar.domain.state.CalendarUiEvent
import com.singularity.todo.feature.calendar.domain.state.CalendarUiState
import com.singularity.todo.feature.calendar.presentation.viewmodel.CalendarDeps
import com.singularity.todo.feature.calendar.presentation.viewmodel.CalendarViewModel
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.Month
import kotlinx.datetime.TimeZone
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Tests for [CalendarViewModel] intents and state transitions.
 *
 * ## Virtual-time note
 *
 * [FakeProfileAwareCurrentUser] starts collectors eagerly, so the calendar's data
 * reaches the ViewModel without the test having to wait for anything: the state
 * moves from `Loading` to `Loaded` as soon as the collector runs.
 *
 * The clock is read again once a minute, and the minute is a `delay` in the
 * ViewModel's own scope: the tests that are about the clock advance the virtual
 * time of the coroutine test scheduler, and no test waits on the wall clock.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
class CalendarViewModelTest {
    private val testUserId = UserId("test-user")
    private val anchor = LocalDate(2026, Month.SEPTEMBER, 1)

    /** A minute of the calendar's clock, in virtual milliseconds. */
    private val aMinute = 60_000L

    private val fakeTaskRepo = FakeTaskRepository()
    private val fakeCurrentUser =
        FakeProfileAwareCurrentUser(
            FakeAuthRepository(
                initialSession =
                    com.singularity.todo.core.auth.Session
                        .Anonymous(testUserId),
            ),
        )

    // Must share the same ProfileAwareCurrentUser so that all internal collectors
    // run on the test dispatcher — the test scheduler can then drive them to completion.
    private val fakeReminderRepo = FakeReminderRepository(fakeCurrentUser)

    private fun createVm(
        initialDate: LocalDate = anchor,
        initialMode: CalendarViewMode = CalendarViewMode.MONTH,
        scope: CoroutineScope,
        clock: FakeClock = FakeClock(Instant.parse("2026-09-01T00:00:00Z")),
    ) = CalendarViewModel(
        deps =
            CalendarDeps(
                taskRepo = fakeTaskRepo,
                reminderRepo = fakeReminderRepo,
                logger = Logger.withTag("CalendarTest"),
                // Deterministic — the same moment as the anchor, so the date
                // math is predictable and the now-line has a known hour.
                clock = clock,
                timeZone = TimeZone.UTC,
                draftStore = FakeDraftStore(),
            ),
        initialDate = initialDate,
        initialMode = initialMode,
        scope = testScope(scope),
    )

    private fun seedTask(
        id: String,
        title: String,
        dueDate: LocalDate,
        dueTime: LocalTime? = null,
        completedAt: kotlin.time.Instant? = null,
    ) {
        fakeTaskRepo.seed(
            Task(
                id = TaskId.fromString(id),
                title = title,
                userId = testUserId,
                dueDate = dueDate,
                dueTime = dueTime,
                completedAt = completedAt,
                createdAt = kotlin.time.Instant.fromEpochMilliseconds(0),
                updatedAt = kotlin.time.Instant.fromEpochMilliseconds(0),
            ),
        )
    }

    // ─── date selection mode ───────────────────────────────────────────────
    //
    // The mode picks several days for one task. A long press on a day that
    // holds tasks enters it; a tap then picks a day instead of opening it.
    //
    // The selection is asserted on [CalendarViewModel.dateSelection] rather than
    // on the screen state: the screen state only exists once the calendar's data
    // has loaded, and this harness never gets there — see the file's header. The
    // picking does not depend on the data, so it is not tested through it.

    @Test
    fun `entering the selection mode selects the day that was pressed`() =
        runTest {
            val vm = createVm(scope = backgroundScope, initialDate = anchor, initialMode = CalendarViewMode.MONTH)

            vm.onIntent(CalendarIntent.EnterDateSelectionMode(LocalDate(2026, Month.SEPTEMBER, 16)))

            assertTrue(vm.dateSelection.value.isActive, "the mode is on")
            assertEquals(setOf(LocalDate(2026, Month.SEPTEMBER, 16)), vm.dateSelection.value.dates)
        }

    @Test
    fun `a tap in the selection mode picks a day instead of opening it`() =
        runTest {
            val vm = createVm(scope = backgroundScope, initialDate = anchor, initialMode = CalendarViewMode.MONTH)
            vm.onIntent(CalendarIntent.EnterDateSelectionMode(LocalDate(2026, Month.SEPTEMBER, 16)))

            vm.onIntent(CalendarIntent.DayClicked(LocalDate(2026, Month.SEPTEMBER, 18)))

            assertEquals(
                setOf(LocalDate(2026, Month.SEPTEMBER, 16), LocalDate(2026, Month.SEPTEMBER, 18)),
                vm.dateSelection.value.dates,
            )
        }

    @Test
    fun `a second tap on the same day unpicks it`() =
        runTest {
            val vm = createVm(scope = backgroundScope, initialDate = anchor, initialMode = CalendarViewMode.MONTH)
            vm.onIntent(CalendarIntent.EnterDateSelectionMode(LocalDate(2026, Month.SEPTEMBER, 16)))

            vm.onIntent(CalendarIntent.DayClicked(LocalDate(2026, Month.SEPTEMBER, 16)))

            assertTrue(
                vm.dateSelection.value.dates
                    .isEmpty(),
                "a day that is tapped twice is not picked",
            )
        }

    @Test
    fun `leaving the selection mode forgets the picked days`() =
        runTest {
            val vm = createVm(scope = backgroundScope, initialDate = anchor, initialMode = CalendarViewMode.MONTH)
            vm.onIntent(CalendarIntent.EnterDateSelectionMode(LocalDate(2026, Month.SEPTEMBER, 16)))

            vm.onIntent(CalendarIntent.ExitDateSelectionMode)

            assertFalse(vm.dateSelection.value.isActive)
            assertTrue(
                vm.dateSelection.value.dates
                    .isEmpty(),
            )
        }

    // ─── date-to-DAY navigation ────────────────────────────────────────────
    //
    // In WEEK/FOUR_DAYS a date column is not the day view, so the row header and
    // the collapsed all-day overflow need an explicit route into DAY. OpenDay is
    // that route; DayClicked keeps its old semantics (enter DAY only from MONTH).

    @Test
    fun `OpenDay from WEEK switches to DAY and keeps the date`() =
        runTest {
            val vm = createVm(scope = backgroundScope, initialMode = CalendarViewMode.WEEK)
            val date = LocalDate(2026, Month.SEPTEMBER, 18)

            vm.onIntent(CalendarIntent.OpenDay(date))

            assertEquals(CalendarViewMode.DAY, vm.calendarState.value.viewMode)
            assertEquals(date, vm.calendarState.value.anchor)
        }

    @Test
    fun `OpenDay from FOUR_DAYS switches to DAY`() =
        runTest {
            val vm = createVm(scope = backgroundScope, initialMode = CalendarViewMode.FOUR_DAYS)
            val date = LocalDate(2026, Month.SEPTEMBER, 18)

            vm.onIntent(CalendarIntent.OpenDay(date))

            assertEquals(CalendarViewMode.DAY, vm.calendarState.value.viewMode)
            assertEquals(date, vm.calendarState.value.anchor)
        }

    @Test
    fun `DayClicked in WEEK still keeps the mode`() =
        runTest {
            val vm = createVm(scope = backgroundScope, initialMode = CalendarViewMode.WEEK)
            val date = LocalDate(2026, Month.SEPTEMBER, 18)

            vm.onIntent(CalendarIntent.DayClicked(date))

            assertEquals(CalendarViewMode.WEEK, vm.calendarState.value.viewMode)
            assertEquals(date, vm.calendarState.value.anchor)
        }

    @Test
    fun `OpenDay in the selection mode picks the day instead of leaving the mode`() =
        runTest {
            val vm = createVm(scope = backgroundScope, initialMode = CalendarViewMode.WEEK)
            val first = LocalDate(2026, Month.SEPTEMBER, 16)
            val second = LocalDate(2026, Month.SEPTEMBER, 18)
            vm.onIntent(CalendarIntent.EnterDateSelectionMode(first))

            vm.onIntent(CalendarIntent.OpenDay(second))

            assertEquals(CalendarViewMode.WEEK, vm.calendarState.value.viewMode)
            assertTrue(vm.dateSelection.value.isActive)
            assertEquals(setOf(first, second), vm.dateSelection.value.dates)
        }

    // ─── initial state ─────────────────────────────────────────────────────

    @Test
    fun `initial state is Loading`() =
        runTest {
            val vm = createVm(scope = backgroundScope)
            assertIs<CalendarUiState.Loading>(vm.stateFlow.value)
        }

    // ─── intent handlers (smoke tests — no crash) ─────────────────────────

    @Test
    fun `ViewModeChanged changes mode`() =
        runTest {
            val vm = createVm(scope = backgroundScope, initialMode = CalendarViewMode.MONTH)
            vm.onIntent(CalendarIntent.ViewModeChanged(CalendarViewMode.WEEK))
            assertEquals(CalendarViewMode.WEEK, vm.calendarState.value.viewMode)
        }

    @Test
    fun `GoNext moves anchor forward one month`() =
        runTest {
            val vm = createVm(scope = backgroundScope, initialDate = anchor, initialMode = CalendarViewMode.MONTH)
            vm.onIntent(CalendarIntent.GoNext)
            assertEquals(LocalDate(2026, Month.OCTOBER, 1), vm.calendarState.value.anchor)
        }

    @Test
    fun `GoPrevious moves anchor back one month`() =
        runTest {
            val vm = createVm(scope = backgroundScope, initialDate = anchor, initialMode = CalendarViewMode.MONTH)
            vm.onIntent(CalendarIntent.GoPrevious)
            assertEquals(LocalDate(2026, Month.AUGUST, 1), vm.calendarState.value.anchor)
        }

    // ─── the supported years are the end of the road ────────────────────────
    //
    // The calendar supports the years 1900 … 2200, and its month pager holds a page
    // for every month of them. A month step past the end of that domain leaves the
    // state on a month the pager has no page for: the data and the header move on,
    // and the grid stays where it was.

    @Test
    fun `GoNext in MONTH at the last supported month stays there`() =
        runTest {
            val lastMonth = LocalDate(2200, Month.DECEMBER, 1)
            val vm = createVm(scope = backgroundScope, initialDate = lastMonth, initialMode = CalendarViewMode.MONTH)

            vm.onIntent(CalendarIntent.GoNext)

            assertEquals(lastMonth, vm.calendarState.value.anchor)
        }

    @Test
    fun `GoPrevious in MONTH at the first supported month stays there`() =
        runTest {
            val firstMonth = LocalDate(1900, Month.JANUARY, 1)
            val vm = createVm(scope = backgroundScope, initialDate = firstMonth, initialMode = CalendarViewMode.MONTH)

            vm.onIntent(CalendarIntent.GoPrevious)

            assertEquals(firstMonth, vm.calendarState.value.anchor)
        }

    @Test
    fun `GoNext in MONTH from the month before the last one reaches the last one`() =
        runTest {
            val vm =
                createVm(
                    scope = backgroundScope,
                    initialDate = LocalDate(2200, Month.NOVEMBER, 1),
                    initialMode = CalendarViewMode.MONTH,
                )

            vm.onIntent(CalendarIntent.GoNext)

            assertEquals(LocalDate(2200, Month.DECEMBER, 1), vm.calendarState.value.anchor)
        }

    @Test
    fun `GoPrevious in MONTH from the month after the first one reaches the first one`() =
        runTest {
            val vm =
                createVm(
                    scope = backgroundScope,
                    initialDate = LocalDate(1900, Month.FEBRUARY, 1),
                    initialMode = CalendarViewMode.MONTH,
                )

            vm.onIntent(CalendarIntent.GoPrevious)

            assertEquals(LocalDate(1900, Month.JANUARY, 1), vm.calendarState.value.anchor)
        }

    @Test
    fun `GoNext and GoPrevious in MONTH move exactly one month`() =
        runTest {
            val vm = createVm(scope = backgroundScope, initialDate = anchor, initialMode = CalendarViewMode.MONTH)

            vm.onIntent(CalendarIntent.GoNext)
            assertEquals(LocalDate(2026, Month.OCTOBER, 1), vm.calendarState.value.anchor)

            vm.onIntent(CalendarIntent.GoPrevious)
            assertEquals(LocalDate(2026, Month.SEPTEMBER, 1), vm.calendarState.value.anchor)
        }

    @Test
    fun `the day and week views step past the supported years unchanged`() =
        runTest {
            val lastDay = LocalDate(2200, Month.DECEMBER, 31)
            val dayVm = createVm(scope = backgroundScope, initialDate = lastDay, initialMode = CalendarViewMode.DAY)
            dayVm.onIntent(CalendarIntent.GoNext)
            assertEquals(LocalDate(2201, Month.JANUARY, 1), dayVm.calendarState.value.anchor)

            val weekVm = createVm(scope = backgroundScope, initialDate = lastDay, initialMode = CalendarViewMode.WEEK)
            weekVm.onIntent(CalendarIntent.GoNext)
            assertEquals(LocalDate(2201, Month.JANUARY, 7), weekVm.calendarState.value.anchor)

            val fourDaysVm =
                createVm(scope = backgroundScope, initialDate = lastDay, initialMode = CalendarViewMode.FOUR_DAYS)
            fourDaysVm.onIntent(CalendarIntent.GoNext)
            assertEquals(LocalDate(2201, Month.JANUARY, 4), fourDaysVm.calendarState.value.anchor)
        }

    @Test
    fun `the month view opens on the nearest supported month`() =
        runTest {
            val vm =
                createVm(
                    scope = backgroundScope,
                    initialDate = LocalDate(2201, Month.JANUARY, 15),
                    initialMode = CalendarViewMode.MONTH,
                )

            assertEquals(LocalDate(2200, Month.DECEMBER, 1), vm.calendarState.value.anchor)
        }

    @Test
    fun `entering the month view from an anchor outside the supported years normalizes the month`() =
        runTest {
            val vm =
                createVm(
                    scope = backgroundScope,
                    initialDate = LocalDate(2201, Month.JANUARY, 15),
                    initialMode = CalendarViewMode.DAY,
                )
            runCurrent()

            vm.onIntent(CalendarIntent.ViewModeChanged(CalendarViewMode.MONTH))
            runCurrent()

            assertEquals(CalendarViewMode.MONTH, vm.calendarState.value.viewMode)
            assertEquals(LocalDate(2200, Month.DECEMBER, 1), vm.calendarState.value.anchor)

            // The state names the same month the calendar shows: the header, the
            // grid and the pager are one month, not three.
            val loaded = assertIs<CalendarUiState.Loaded>(vm.stateFlow.value)
            assertEquals("December 2200", loaded.headerLabel)
        }

    @Test
    fun `GoNext moves anchor forward one day in DAY mode`() =
        runTest {
            val dayAnchor = LocalDate(2026, Month.SEPTEMBER, 16)
            val vm = createVm(scope = backgroundScope, initialDate = dayAnchor, initialMode = CalendarViewMode.DAY)
            vm.onIntent(CalendarIntent.GoNext)
            assertEquals(LocalDate(2026, Month.SEPTEMBER, 17), vm.calendarState.value.anchor)
        }

    @Test
    fun `GoToday resets anchor to today`() =
        runTest {
            val otherDate = LocalDate(2025, Month.JANUARY, 1)
            val vm = createVm(scope = backgroundScope, initialDate = otherDate, initialMode = CalendarViewMode.MONTH)
            vm.onIntent(CalendarIntent.GoToday)
            assertEquals(anchor, vm.calendarState.value.anchor)
        }

    @Test
    fun `DayClicked in MONTH mode switches to DAY on clicked date`() =
        runTest {
            val vm = createVm(scope = backgroundScope, initialMode = CalendarViewMode.MONTH)
            vm.onIntent(CalendarIntent.DayClicked(LocalDate(2026, Month.SEPTEMBER, 22)))
            assertEquals(CalendarViewMode.DAY, vm.calendarState.value.viewMode)
            assertEquals(LocalDate(2026, Month.SEPTEMBER, 22), vm.calendarState.value.anchor)
        }

    @Test
    fun `DayClicked in DAY mode moves anchor to clicked date`() =
        runTest {
            val vm = createVm(scope = backgroundScope, initialMode = CalendarViewMode.DAY)
            vm.onIntent(CalendarIntent.DayClicked(LocalDate(2026, Month.SEPTEMBER, 22)))
            assertEquals(LocalDate(2026, Month.SEPTEMBER, 22), vm.calendarState.value.anchor)
        }

    @Test
    fun `ToggleMiniCalendar toggles open state`() =
        runTest {
            val vm = createVm(scope = backgroundScope)
            vm.onIntent(CalendarIntent.ToggleMiniCalendar)
            assertTrue(vm.calendarState.value.isMiniOpen)
            vm.onIntent(CalendarIntent.ToggleMiniCalendar)
            assertFalse(vm.calendarState.value.isMiniOpen)
        }

    @Test
    fun `DismissMiniCalendar closes mini calendar`() =
        runTest {
            val vm = createVm(scope = backgroundScope)
            vm.onIntent(CalendarIntent.ToggleMiniCalendar) // open first
            vm.onIntent(CalendarIntent.DismissMiniCalendar) // then dismiss
            assertFalse(vm.calendarState.value.isMiniOpen)
        }

    // ─── TaskClicked emits NavigateToTask event ──────────────────────────────
    // Note: Collecting SharedFlow.first() inside runTest creates a coroutine that
    // the TestScope tracks. We use backgroundScope to avoid UncompletedCoroutinesError.
    @Test
    fun `TaskClicked emits NavigateToTask event with correct taskId`() =
        runTest {
            @Suppress("UNCHECKED_CAST")
            val vm = createVm(scope = backgroundScope)
            val taskId = TaskId.generate()

            vm.onIntent(CalendarIntent.TaskClicked(taskId))
            // runCurrent(), not advanceUntilIdle(): the calendar reads its
            // clock once a minute, and a ticker that never runs out makes
            // “advance until idle” a wait that never ends. What this
            // test needs is the emission of the event, and that is a task of
            // the current virtual moment.
            runCurrent()

            val event = vm.events.first()
            assertIs<CalendarUiEvent.NavigateToTask>(event)
            assertEquals(taskId, event.taskId)
        }

    // ─── FakeTaskRepository integration ───────────────────────────────────

    @Test
    fun `seeded tasks are visible in repository`() =
        runTest {
            seedTask("t1", "Meeting", LocalDate(2026, Month.SEPTEMBER, 16))
            val tasks = fakeTaskRepo.tasks.first()
            assertEquals(1, tasks.size)
            assertEquals("Meeting", tasks["t1"]?.title)
        }

    @Test
    fun `seeded tasks with dueTime have correct dueTime`() =
        runTest {
            seedTask("t1", "Standup", LocalDate(2026, Month.SEPTEMBER, 16), LocalTime(9, 0))
            val tasks = fakeTaskRepo.tasks.first()
            assertEquals(LocalTime(9, 0), tasks["t1"]?.dueTime)
        }

    @Test
    fun `completed tasks have non-null completedAt`() =
        runTest {
            seedTask(
                id = "t1",
                title = "Done task",
                dueDate = LocalDate(2026, Month.SEPTEMBER, 16),
                completedAt = kotlin.time.Instant.fromEpochMilliseconds(1),
            )
            val tasks = fakeTaskRepo.tasks.first()
            assertNotNull(tasks["t1"]?.completedAt)
        }

    // ─── the clock ─────────────────────────────────────────────────────────
    //
    // The calendar's "now" is a reading of the injected clock, and a screen
    // left open has to keep telling the truth: a now-line that stops at the
    // hour the calendar was opened at is a lie told by a calendar that looks
    // alive. The clock is therefore read again every minute — whether or not
    // the repository has anything to say.
    //
    // The repository is the quiet one in these tests on purpose: a repository
    // that emitted every minute would hide the defect, because the emission
    // would refresh the clock on the way through.
    //
    // Virtual time only: the minute is a delay in the ViewModel's own scope,
    // and the test advances it with the coroutine test scheduler.

    @Test
    fun `the state's now follows the clock while the repository stays quiet`() =
        runTest {
            val clock = FakeClock(Instant.parse("2026-09-01T10:00:00Z"))
            val vm = createVm(scope = backgroundScope, clock = clock)
            runCurrent()

            val loaded = vm.stateFlow.value
            assertIs<CalendarUiState.Loaded>(loaded, "the calendar did not load")
            assertEquals(LocalDateTime(2026, 9, 1, 10, 0), loaded.now)

            // The clock moves; the repository says nothing at all.
            clock.setNow(Instant.parse("2026-09-01T10:00:30Z"))
            advanceTimeBy(aMinute + 1_000)
            runCurrent()

            val after = vm.stateFlow.value
            assertIs<CalendarUiState.Loaded>(after)
            assertEquals(
                LocalDateTime(2026, 9, 1, 10, 0, 30),
                after.now,
                "the state did not follow the clock — nothing else would have refreshed it",
            )
        }

    @Test
    fun `the crossing of midnight moves today`() =
        runTest {
            val clock = FakeClock(Instant.parse("2026-09-01T23:59:30Z"))
            val vm = createVm(scope = backgroundScope, clock = clock)
            runCurrent()

            val before = vm.stateFlow.value
            assertIs<CalendarUiState.Loaded>(before)
            assertEquals(LocalDate(2026, Month.SEPTEMBER, 1), before.today)

            clock.setNow(Instant.parse("2026-09-02T00:00:30Z"))
            advanceTimeBy(aMinute + 1_000)
            runCurrent()

            val after = vm.stateFlow.value
            assertIs<CalendarUiState.Loaded>(after)
            assertEquals(
                LocalDate(2026, Month.SEPTEMBER, 2),
                after.today,
                "today is still the day the clock left behind",
            )
            assertEquals(LocalDate(2026, Month.SEPTEMBER, 2), after.now.date)
        }

    @Test
    fun `the calendar does not have to be reopened for the clock to be read again`() =
        runTest {
            val clock = FakeClock(Instant.parse("2026-09-01T08:00:00Z"))
            val vm = createVm(scope = backgroundScope, clock = clock)
            runCurrent()
            val before = vm.stateFlow.value
            assertIs<CalendarUiState.Loaded>(before)

            // No intent is sent: the same instance, still open, has to notice
            // that the clock moved.
            clock.setNow(Instant.parse("2026-09-01T08:05:00Z"))
            advanceTimeBy(aMinute + 1_000)
            runCurrent()

            val after = vm.stateFlow.value
            assertIs<CalendarUiState.Loaded>(after)
            assertEquals(LocalDateTime(2026, 9, 1, 8, 5), after.now)
        }

    @Test
    fun `the ticks do not ask the repository for its tasks again`() =
        runTest {
            val clock = FakeClock(Instant.parse("2026-09-01T10:00:00Z"))
            val vm = createVm(scope = backgroundScope, clock = clock)
            runCurrent()
            assertIs<CalendarUiState.Loaded>(vm.stateFlow.value)
            val callsAfterLoad = fakeTaskRepo.observeByFilterCalls

            // Five minutes of ticks: the clock moves five times, and the
            // calendar's query is opened once — not once per minute.
            repeat(5) { minute ->
                clock.advance(1.minutes)
                advanceTimeBy(aMinute + 1_000)
                runCurrent()
                assertEquals(
                    callsAfterLoad,
                    fakeTaskRepo.observeByFilterCalls,
                    "the minute $minute re-opened the calendar's query",
                )
            }
        }

    @Test
    fun `the clock is not read again once the ViewModel's scope is closed`() =
        runTest {
            val clock = FakeClock(Instant.parse("2026-09-01T10:00:00Z"))
            val scope = testScope(backgroundScope)
            val vm =
                CalendarViewModel(
                    deps =
                        CalendarDeps(
                            taskRepo = fakeTaskRepo,
                            reminderRepo = fakeReminderRepo,
                            clock = clock,
                            timeZone = TimeZone.UTC,
                            logger = Logger.withTag("CalendarTest"),
                            draftStore = FakeDraftStore(),
                        ),
                    initialDate = anchor,
                    initialMode = CalendarViewMode.MONTH,
                    scope = scope,
                )
            runCurrent()
            val before = vm.stateFlow.value
            assertIs<CalendarUiState.Loaded>(before)

            scope.close()
            clock.setNow(Instant.parse("2026-09-01T10:30:00Z"))
            advanceTimeBy(aMinute + 1_000)
            runCurrent()

            val after = vm.stateFlow.value
            assertIs<CalendarUiState.Loaded>(after)
            assertEquals(
                before.now,
                after.now,
                "the clock was still read after the ViewModel's scope was closed",
            )
        }
}
