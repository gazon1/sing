---
title: 'The calendar reads one injected local date-time'
date: 2026-12-15
status: accepted
tags: ['calendar', 'clock', 'compose', 'testing']
issue: '#3620'
---

# The calendar reads one injected local date-time

## Context

The calendar screen draws two things that depend on "now": the badge that
marks today, and the line that marks the current hour in the time grid. They
did not come from the same reading.

The badge's date came from `CalendarDeps.today` — a `LocalDate` pre-computed
in the DI module and captured for the lifetime of the ViewModel. The now-line
read the clock itself, inside the time grid, through `Clock.System` and the
system default time zone.

Three defects follow from that split:

- A test could pin the date and not the hour, so the hour the grid drew was
  whatever the machine's wall clock said while the test ran.
- The two readings could disagree about the day. A zone offset that crossed
  midnight put the now-line on a day the header did not call today.
- A screen left open across noon kept the badge's day and picked up the new
  hour, so one screen showed two different times.

The `Clock.System` read was also unreachable from a test by construction: it
was not a parameter of anything, so no test could substitute for it.

## Idea

"Now" is one fact about the world, so the screen should read it once, from a
clock it was given, in a zone it was given, and pass that one value down.
Everything that needs the date takes the date part of it; everything that
needs the hour takes the hour part of it. A second, separately-derived date is
not a second source of truth — it is a second thing to keep in sync.

## Decision

- `CalendarDeps` takes a `kotlin.time.Clock` and a `kotlinx.datetime.TimeZone`
  instead of a pre-computed `today`. Both are required parameters: a defaulted
  `Clock.System` would be exactly the machine-dependent reading the injected
  clock is here to remove.
- `CalendarDiModule` wires them from the graph (`Clock` and
  `TimeZoneProvider` are registered in `CoreDiModule`). The module reads no
  clock of its own; it wires one.
- The ViewModel reads the local date-time through the existing
  `core.platform.localTimeAt(clock, zone)` helper and holds it in
  `currentNow`.
- The clock is read on a heartbeat, not only when the data changes. A cold
  flow of the ViewModel's own scope emits one reading of the clock every
  60 seconds — the resolution the screen actually shows — and the calendar's
  task flow is combined with it at the already-open request. A tick refreshes
  `currentNow` and the state; it never re-subscribes the repository, so the
  Room flow is not re-read every minute.
- The reading is taken where the state is built, not where the task flow
  emits. A task that arrives between two ticks therefore carries the current
  time, and a tick that arrives between two tasks refreshes the time without
  asking for the tasks again.
- A screen left open across noon or midnight shows the new time without being
  reopened: the day turns over on the tick, not on the next task change.
- `CalendarUiState.Loaded` carries `now: LocalDateTime`. `today` is a derived
  property (`now.date`), not a stored field: two stored fields could drift.
- `TimeGridView` takes `now: LocalDateTime` instead of `today: LocalDate`, and
  reads neither `Clock.System` nor `TimeZone.currentSystemDefault()`. The
  now-line's position and its "is this the day I am looking at" check are
  both projections of the same value.

The reading is a local date-time, not a UTC instant: the now-line belongs on
the hour the user sees on their own watch.

## Rationale

The pre-computed date was chosen to keep the ViewModel's construction
non-blocking. The injected clock keeps that property — reading a clock is not
a blocking operation — while also making the hour reachable from a test, which
the pre-computed date was not.

Deriving `today` from `now` is the part that removes a class of bug rather than
one instance. A stored `today` next to a stored `now` would be correct until
the first frame where they disagreed, and there would be no test that could
tell the two situations apart.

The time grid's own clock read had no reason to exist: the screen already knew
the time, and a component that reads a global to answer a question its caller
already answered is a component that cannot be tested.

## Consequences

- A test that overrides `Clock` or `TimeZoneProvider` in its Koin module
  changes the date and the hour the calendar hangs on, together.
- The calendar's `Loaded` state is now reachable only through the clock and
  the zone, so a desktop test can draw a now-line at a known position on a
  known day without touching the machine's clock.
- `CalendarUiState.Loaded.today` still exists for callers that want the date,
  but it cannot be set independently of `now`.
- `CalendarDeps` is a different shape than it was, so every construction site
  outside `CalendarDiModule` has to change. There is one, and it is a test.
- The `NoDirectClockSystemRule` has no suppression left to justify in
  `feature/calendar/`: the direct system read is gone, not hidden.
- The ViewModel's scope holds a flow that never completes, so a test that
  drives it cannot use `advanceUntilIdle()`: there is no idle to reach. Tests
  advance the virtual clock explicitly (`advanceTimeBy(60_000)`) or let the
  already-scheduled work run (`runCurrent()`).
- Closing the ViewModel's scope stops the heartbeat: the ticker lives in the
  ViewModel's scope and the scope is the only owner of it.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/presentation/viewmodel/CalendarDeps.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/presentation/viewmodel/CalendarViewModel.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/domain/state/CalendarUiState.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/di/CalendarDiModule.kt`
- `core-base/src/commonMain/kotlin/com/singularity/todo/core/platform/Clock.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/platform/LocalTimeAtTest.kt`
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/feature/calendar/presentation/components/calendar/TimeGridNowLineTest.kt`
