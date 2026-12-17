---
title: "The month view commits only what the user reached"
date: 2026-12-16
status: accepted
tags: [calendar, paging, ui]
---

## Context

Two defects shared one root: the month view's contract with the pager and
with the supported years was never written down.

**The stale page was committed.** The pager lives in the month view, so the
other views leave it on the page the month view was on. Coming back to the
month view, the pager was still on the old page, and the effect that reads the
settled page read that page as a month the user had chosen: it committed it,
the anchor moved to it, and the calendar walked back to the month the user had
left — while the anchor said otherwise. The grid, the header and the state
named three different months, and the calendar committed a month nobody
swiped to.

**The month step walked off the edge of the domain.** `goNext` and
`goPrevious` moved a month without asking whether there was a month to move
to: December 2200 stepped to January 2201, and January 1900 stepped to
December 1899. The pager's window holds the months of the supported years and
nothing else, so the grid stayed on December 2200 while the state, the query
and the header moved to January 2201 — and `YearMonth`'s own guard turned the
anchor into a crash on the way.

## Idea

The pager commits a month when the **user** reaches one. The calendar's own
moves — the pager being brought to the anchor's month — are not the user's
reaching, and a page the calendar left behind is not a page to commit.

The month view shows months of the supported domain, so its navigation stops
at the edge of the domain: there is no month after December 2200, and a step
there is a step that goes nowhere.

## Decision

**1. The page the month view opened on is not a commit.**
`MonthGridPagerEffects` remembers the page the pager was on when the month
view opened. The first page the month view sees is not committed if it is that
page: the month view opens on the anchor's month, and a page that is not that
page is a page an earlier month view left the pager on. The pager is then
brought to the anchor's month, and that month is what the month view shows.
Every page after that is a page the user reached, and every one of them is
committed.

**2. The month step stops at the edge of the supported years.** The domain
logic owns the boundary: `goNextMonth` and `goPreviousMonth` move exactly one
month and stay put at the last and the first supported month. `goNext` and
`goPrevious` delegate their month branch to them, so there is one policy, and
the day, week and four-day views keep their own navigation unchanged.

**3. A month view opens on a month of the supported domain.** An anchor from
outside the supported years — the day view can walk there — is given the
nearest month that exists: January 2201 becomes December 2200, December 1899
becomes January 1900. The ViewModel normalises the anchor when it opens in
the month view and when it enters it, and the domain helper
`supportedMonthOf` is the one that knows the nearest month, so the grid, the
pager and the header cannot name three different months.

## Rationale

**Why the opened page is skipped rather than the commit suppressed.** A
suppressed commit would be a rule about *how many* commits happen; the opened
page is a rule about *which* page is one. The page the month view opened on
is the page the calendar was not asked to show, and every page after it is one
the user reached. The rule is local to the effect that reads the settled page
and needs no flag from the ViewModel.

**Why the boundary is in the domain and not in the ViewModel.** The pager's
window is the domain's arithmetic: it holds the months of 1900-01 … 2200-12,
one for one. A month step that leaves that window leaves the calendar showing
a month it cannot show. The check therefore belongs with the arithmetic that
defines the window, and the ViewModel keeps calling one navigation function.

**Why the other views keep walking.** The supported years bound the months the
calendar shows, not the days it walks through. A day view that steps to
January 2201 shows a day, and there is no month about to be missing from the
grid — only the month view, which is normalised when it opens.

## Consequences

- One swipe commits one month, and coming back to the month view commits
  nothing: the grid shows the month of the anchor.
- December 2200 has no next month and January 1900 has no previous one; both
  steps are no-ops, and the state does not move.
- A month view always shows a month of the supported domain, and the header,
  the grid and the state name the same month.
- The pager's page is never left outside its window, and the anchor is never
  a month the pager has no page for.

## Links
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/domain/logic/CalendarDateMath.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/presentation/components/calendar/MonthGridView.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/presentation/viewmodel/CalendarViewModel.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/calendar/CalendarViewModelTest.kt`
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/feature/calendar/presentation/screen/CalendarHeaderModeTest.kt`
- `docs/decisions/2026-12-16-the-month-pager-has-a-window-of-its-own.md`

