package com.singularity.todo.feature.calendar.presentation.viewmodel

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.observability.reportingScope
import com.singularity.todo.core.platform.localTimeAt
import com.singularity.todo.core.ui.AppMviDiagnostics
import com.singularity.todo.core.ui.MviViewModel
import com.singularity.todo.feature.calendar.domain.logic.CalendarTaskMapper
import com.singularity.todo.feature.calendar.domain.logic.firstDayOfMonth
import com.singularity.todo.feature.calendar.domain.logic.goNext
import com.singularity.todo.feature.calendar.domain.logic.goPrevious
import com.singularity.todo.feature.calendar.domain.logic.headerLabel
import com.singularity.todo.feature.calendar.domain.logic.lastDayOfMonth
import com.singularity.todo.feature.calendar.domain.logic.supportedMonthAnchor
import com.singularity.todo.feature.calendar.domain.logic.visibleRange
import com.singularity.todo.feature.calendar.domain.model.CalendarDateSelection
import com.singularity.todo.feature.calendar.domain.model.CalendarTaskUi
import com.singularity.todo.feature.calendar.domain.model.CalendarViewMode
import com.singularity.todo.feature.calendar.domain.state.CalendarIntent
import com.singularity.todo.feature.calendar.domain.state.CalendarUiEvent
import com.singularity.todo.feature.calendar.domain.state.CalendarUiState
import com.singularity.todo.feature.tasks.domain.model.TaskDraftKeys
import com.singularity.todo.feature.tasks.domain.model.TaskFilter
import com.singularity.todo.feature.tasks.domain.state.DueDateOption
import com.singularity.todo.feature.tasks.domain.state.TaskDraft
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus

/**
 * How often the calendar reads the clock.
 *
 * A minute is the resolution the calendar shows: the now-line moves once a
 * minute, and nothing on the screen claims to be more precise than that.
 */
private const val NOW_REFRESH_INTERVAL_MS = 60_000L

/**
 * ViewModel for the Calendar screen.
 *
 * Data flow:
 * 1. [_calendarState] + [ReminderRepository.observeRecurringTaskIds] → [combine] → [flatMapLatest]
 * 2. [taskRepo.observeByFilter] with ByDateRange → [CalendarTaskMapper] (enriched with recurring IDs)
 * 3. Combined with the clock's minute tick, so the time on the screen is read
 *    again even when the repository has nothing to say
 * 4. Mapped into [CalendarUiState.Loaded] → [state]
 * 5. One-shot events (task click → navigate) → [emit]
 *
 * [CalendarTaskUi.isRecurring] is set by looking up the task ID in the
 * [ReminderRepository.observeRecurringTaskIds] set — loaded once per user switch
 * rather than per-task.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CalendarViewModel(
    private val deps: CalendarDeps,
    initialDate: LocalDate,
    initialMode: CalendarViewMode = CalendarViewMode.MONTH,
    crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
    scope: AutoCloseableCoroutineScope = reportingScope(crashReporter),
) : MviViewModel<CalendarUiState, CalendarIntent, CalendarUiEvent>(
        initialState = CalendarUiState.Loading,
        diagnostics = AppMviDiagnostics(crashReporter),
        scope = scope,
    ) {
    /**
     * The current local date-time, read from the injected clock and zone.
     *
     * The one source of "now" for the whole screen: the now-line, the
     * current-hour scroll and the today badge are all projections of this
     * value, so they cannot answer "which day is it" and "what hour is it"
     * differently.
     *
     * It is re-read on every emission of the calendar's data and once a
     * minute besides, so a screen left open across noon or midnight shows the
     * new time without being reopened.
     */
    @Volatile
    private var currentNow: LocalDateTime = localTimeAt(deps.clock, deps.timeZone)

    /**
     * The clock's heartbeat: one reading of the clock every minute.
     *
     * The reading of the clock used to be taken where the calendar's data
     * was mapped, and the data is emitted when the tasks change. A calendar
     * left open on a quiet day therefore kept the hour it was opened at: the
     * now-line stood still and the day did not turn over at midnight. The
     * heartbeat is what makes the clock a clock and not a by-product of the
     * data.
     *
     * It is a plain flow of the ViewModel's own scope, with no library and no
     * interface of its own: a `delay` between two readings is the whole of
     * it.
     */
    private val nowTicks: Flow<LocalDateTime> =
        flow {
            while (currentCoroutineContext().isActive) {
                emit(localTimeAt(deps.clock, deps.timeZone))
                delay(NOW_REFRESH_INTERVAL_MS)
            }
        }

    /** Today's date — the date part of [currentNow]. */
    private val today: LocalDate get() = currentNow.date

    /**
     * The days picked for one task.
     *
     * The single source of the selection: the screen projects it into
     * [CalendarUiState.Loaded], and the intents write it. It is a flow of its
     * own because the picking does not depend on the calendar's data — a user
     * can pick days before the tasks of the month have loaded, and a rule that
     * only worked once the data arrived would be a rule that sometimes did
     * nothing.
     */
    private val _dateSelection = MutableStateFlow(CalendarDateSelection())

    /** The days picked for one task, readable whether or not the screen has loaded. */
    val dateSelection: StateFlow<CalendarDateSelection> = _dateSelection.asStateFlow()

    /** Selection state — anchor date, view mode, mini panel open/closed. */
    private val _calendarState =
        MutableStateFlow(
            CalendarState(
                // The month view shows a month of the supported domain, so it opens
                // on one: an anchor from outside it has no month to show.
                anchor =
                    if (initialMode == CalendarViewMode.MONTH) {
                        supportedMonthAnchor(initialDate)
                    } else {
                        initialDate
                    },
                viewMode = initialMode,
                isMiniOpen = false,
            ),
        )

    /** Public read access to the calendar's internal state (anchor, mode, mini panel). */
    val calendarState: StateFlow<CalendarState> = _calendarState.asStateFlow()

    init {
        vmScope.launch {
            combine(
                _calendarState,
                _dateSelection,
                deps.reminderRepo.observeRecurringTaskIds(),
            ) { cal, selection, recurringIds ->
                Triple(cal, selection, recurringIds)
            }.flatMapLatest { (cal, selection, recurringIds) ->
                // Extend query window by ±7 days so neighbouring months are preloaded
                val from = firstDayOfMonth(cal.anchor).minus(7, DateTimeUnit.DAY)
                val to = lastDayOfMonth(cal.anchor).plus(7, DateTimeUnit.DAY)
                deps.taskRepo
                    .observeByFilter(TaskFilter.ByDateRange(from, to))
                    // The tick is a heartbeat: the clock is read where the
                    // state is built, so a task that arrives between two
                    // ticks does not carry a minute-old "now", and a tick
                    // that arrives between two tasks refreshes the time
                    // without asking the repository for its tasks again.
                    .combine(nowTicks) { tasks, _ ->
                        val now = localTimeAt(deps.clock, deps.timeZone)
                        currentNow = now
                        val tasksByDate =
                            tasks
                                .map { task ->
                                    CalendarTaskMapper.toCalendarTaskUi(
                                        task,
                                        now.date,
                                        recurringIds.contains(task.id),
                                    )
                                }.groupBy { it.date }
                        cal.toLoadedState(tasksByDate, now).copy(
                            selectedDates = selection.dates.toImmutableSet(),
                            isDateSelectionMode = selection.isActive,
                        )
                    }
            }.collect { setState(it) }
        }
    }

    /**
     * Processes a user intent.
     * NOTE: per AGENTS.md rule — no `.first()` re-fetch inside a debounced collector.
     * [flatMapLatest] above handles window changes reactively.
     */
    override fun onIntent(intent: CalendarIntent) {
        when (intent) {
            is CalendarIntent.ViewModeChanged -> {
                changeViewMode(intent.mode)
            }

            CalendarIntent.GoToday -> {
                _calendarState.value = _calendarState.value.copy(anchor = today)
            }

            CalendarIntent.GoNext -> {
                _calendarState.value =
                    _calendarState.value.copy(
                        anchor = goNext(_calendarState.value.anchor, _calendarState.value.viewMode),
                    )
            }

            CalendarIntent.GoPrevious -> {
                _calendarState.value =
                    _calendarState.value.copy(
                        anchor = goPrevious(_calendarState.value.anchor, _calendarState.value.viewMode),
                    )
            }

            is CalendarIntent.DayClicked -> {
                val current = _calendarState.value
                // In the selection mode a tap picks a day; it does not open it.
                // Without this the first tap of a multi-selection would throw the
                // user out of the mode they just entered.
                if (_dateSelection.value.isActive) {
                    _dateSelection.value = _dateSelection.value.toggle(intent.date)
                } else {
                    _calendarState.value =
                        current.copy(
                            viewMode =
                                if (current.viewMode == CalendarViewMode.MONTH) {
                                    CalendarViewMode.DAY
                                } else {
                                    current.viewMode
                                },
                            anchor = intent.date,
                        )
                }
            }

            is CalendarIntent.OpenDay -> {
                openDay(intent.date)
            }

            CalendarIntent.ToggleMiniCalendar -> {
                _calendarState.value = _calendarState.value.copy(isMiniOpen = !_calendarState.value.isMiniOpen)
            }

            CalendarIntent.DismissMiniCalendar -> {
                _calendarState.value = _calendarState.value.copy(isMiniOpen = false)
            }

            is CalendarIntent.TaskClicked -> {
                vmScope.launch {
                    emit(CalendarUiEvent.NavigateToTask(intent.taskId))
                }
            }

            is CalendarIntent.MonthPageChanged -> {
                // The anchor is the month the calendar is *on* — the month the grid
                // shows and the header names. It is not the pager's coordinate
                // system: which month each page holds is the pager's own window
                // (see MonthPager), and that window does not follow the anchor.
                // So a settled page is committed as the month it holds, and the
                // anchor moves to it once.
                //
                // Dedupe against current anchor: a swipe that settles on the same
                // month it started on must not cancel and re-subscribe the Room flow.
                val newAnchor = LocalDate(intent.month.year, intent.month.month, 1)
                if (newAnchor != _calendarState.value.anchor) {
                    _calendarState.value = _calendarState.value.copy(anchor = newAnchor)
                }
            }

            is CalendarIntent.EmptyCellLongPressed -> {
                vmScope.launch {
                    emit(CalendarUiEvent.ShowCreateTaskSheet(intent.date))
                }
            }

            is CalendarIntent.EnterDateSelectionMode -> {
                _dateSelection.value = _dateSelection.value.enter(intent.date)
            }

            is CalendarIntent.ToggleDateSelection -> {
                _dateSelection.value = _dateSelection.value.toggle(intent.date)
            }

            CalendarIntent.ExitDateSelectionMode -> {
                _dateSelection.value = _dateSelection.value.exit()
            }

            CalendarIntent.CreateTaskOnSelectedDates -> {
                createTaskOnSelectedDates()
            }
        }
    }

    /**
     * Opens [date] in DAY view, unless a day-picking session is active.
     *
     * Picking mode still owns the tap: opening a date must not throw the user
     * out of a selection they are building.
     */
    private fun openDay(date: LocalDate) {
        if (_dateSelection.value.isActive) {
            _dateSelection.value = _dateSelection.value.toggle(date)
        } else {
            _calendarState.value =
                _calendarState.value.copy(
                    viewMode = CalendarViewMode.DAY,
                    anchor = date,
                )
        }
    }

    /**
     * Changes the view mode.
     *
     * The month view shows a month of the supported domain, so an anchor from
     * outside it — the day view can walk there — is given the nearest month that
     * exists: the grid, the pager and the header then name the same month.
     */
    private fun changeViewMode(mode: CalendarViewMode) {
        val current = _calendarState.value
        _calendarState.value =
            current.copy(
                viewMode = mode,
                anchor = if (mode == CalendarViewMode.MONTH) supportedMonthAnchor(current.anchor) else current.anchor,
            )
    }

    /**
     * Writes the picked days into a draft and asks for the editor.
     *
     * The draft is the channel: the calendar does not create the task, and the
     * editor does not know where the days came from. Writing a draft and
     * pointing the editor at it means the task is created by exactly the same
     * code as a task created from the agenda.
     */
    private fun createTaskOnSelectedDates() =
        vmScope.launch {
            val dates = _dateSelection.value.dates.sorted()
            if (dates.isEmpty()) return@launch
            val primary = dates.first()
            val draft =
                TaskDraft(
                    dueDate = DueDateOption.Custom(primary, primary.toString()),
                    extraDueDates = dates.drop(1),
                )
            deps.draftStore.save(TaskDraftKeys.CALENDAR_MULTI_DATE, draft, TaskDraft.serializer())
            emit(CalendarUiEvent.NavigateToCreateWithDates(TaskDraftKeys.CALENDAR_MULTI_DATE))
        }

    /** Calendar state (anchor, mode, mini panel). */
    data class CalendarState(val anchor: LocalDate, val viewMode: CalendarViewMode, val isMiniOpen: Boolean) {
        fun toLoadedState(
            tasksByDate: Map<LocalDate, List<CalendarTaskUi>>,
            now: LocalDateTime,
        ): CalendarUiState.Loaded {
            val dates = visibleRange(anchor, viewMode)
            return CalendarUiState.Loaded(
                anchor = anchor,
                viewMode = viewMode,
                visibleDates = dates.toImmutableList(),
                tasksByDate = tasksByDate.mapValues { (_, tasks) -> tasks.toImmutableList() }.toImmutableMap(),
                now = now,
                selectedDate = anchor,
                isMiniCalendarOpen = isMiniOpen,
                headerLabel = headerLabel(anchor, viewMode),
                selectedTaskId = null,
            )
        }
    }
}
