---
title: "The month pager has a window of its own"
date: 2026-12-16
status: accepted
tags: [calendar, paging, ui]
supersedes: 2026-12-15-the-month-pager-window-is-clamped-to-the-supported-years
---

## Context

The month pager's page index means a month only relative to something. It was
relative to the *anchor* — the month the calendar is on — and the anchor is
what the calendar changes when the user swipes:

~~~kotlin
LaunchedEffect(state.settledPage, anchorYearMonth) {
    val settledMonth = yearMonthForPage(anchorYearMonth, state.settledPage)
    if (settledMonth != null && settledMonth != anchorYearMonth) {
        onMonthPageChanged(settledMonth)
    }
}
~~~

So a swipe to page 121 was read as "the month after the anchor", the anchor
moved to that month, and the very same page 121 now meant the month after the
*new* anchor. The effect read it again, committed that month too, and the
months walked away on their own — one commit per commit — until the window ran
out of the supported years. The header, which named the page the pager was on,
showed the month after the one the user had chosen.

`rememberPagerState(initialPage = …)` does not re-initialise an existing
`PagerState`, so a changed anchor did not even move the pager: it changed what
the pager's pages *meant* under the pager's feet.

The first repair gave the pager a window of its own: the window said which
month each page held, and it was re-anchored — moved to a new base month — when
the calendar left its reach or reached its edge.

## Idea

A window that moves is a window that changes what the page under the user's
finger holds, and it changes the number of pages with it. Three things follow,
and all three were observed:

1. **The page under the finger names another month.** The grid and the header
   draw the month of the *page*, and the page's meaning moved before the pager
   could follow it — a frame of the wrong month, every time the window moved.
2. **The number of pages moves.** A window that grows or shrinks changes the
   page count, and a page the pager can no longer hold is a page the pager
   clamps away from under the finger — the settled page changes without the
   user touching anything.
3. **The edge of a moving window is a trap.** The window's last page has
   nothing after it, so a user who swiped there could not swipe on: the
   calendar stopped answering. The re-anchor that was supposed to give the next
   swipe room only ran when the *anchor* changed, and a calendar that was sent
   to the edge month by other means never re-anchored at all.

## Decision

**The pager's pages are the months of the supported years, one for one.**
`MonthWindow.SUPPORTED` (domain) holds 1900-01 … 2200-12; page *n* holds the
*n*-th month of that range. `MonthPager` (presentation) holds the `PagerState`
beside that window, and **the window holds still** for as long as the calendar
runs.

Two rules keep the calendar and the pager in agreement:

1. **A settled page commits one month.** The settled page is read in the
   window, and the commit is deduped against the last committed month. One
   swipe, one commit, one month.
2. **An anchor the pager is not showing moves the pager.** The pager scrolls to
   the page that holds the anchor's month — a move of the pager, not of the
   window — so the page the user is looking at keeps holding the month it
   held.

The domain arithmetic keeps its contract: a non-negative `span`, `Long`
counting, a range clamped to the supported years before it becomes a month, and
one range policy behind all four functions. The window of the pager is that
arithmetic applied to the whole domain (`base = 1900-01`,
`span = SUPPORTED_MONTH_COUNT - 1`).

## Rationale

**Why the window and not the anchor.** The anchor answers "which month is the
calendar on", and the window answers "which month is this page". They are two
different questions, and the bug came from answering the second one with the
first. As long as the anchor moves the window under the pager, every commit
redefines the page the user has just reached.

**Why the window does not move either.** The window has to move when a month
outside its reach cannot be shown otherwise — but the pager can be *moved* to
that month instead, and that is a move the pager itself makes, in the frame the
user asked for. A window that moves changes three things at once (the month's
meaning, the page count, the edge), and Compose's pager cannot change the
meaning of a page in the same frame in which it changes the position: the page
moves in a measure pass, the window moves in a composition. Holding the window
still removes the whole class of bugs instead of repairing its symptoms.

**Why the whole domain and not a ±120-month reach.** A reach around the anchor
has to move with the anchor, and a moving reach is the bug. The pages of the
pager are lazy — the pager composes the pages around the one on screen — so
the reach of the window costs nothing but a number.

## Consequences

- The header names the month on screen, and the committed month is that month.
- A swipe commits exactly one month; the months no longer walk away on their
  own.
- The pager reaches every month of the supported years by scrolling, and the
  edge of the domain is the only place where a swipe has nothing to commit.
- The number of pages never changes, so the current page never leaves the
  pager's range and the settled page never changes without the user.
- `MonthGridView` takes a `MonthPager` instead of a `PagerState`; a caller
  that hoists the pager's state hoists the pair.
- `CalendarDateMath`'s page arithmetic takes a non-negative `span`, counts in
  `Long` and clamps to the supported years before it builds a month, so a
  caller cannot hand the pager an inverted or overflowing range.

## Links

- Issue [#3600](https://github.com/gazon1/sing/issues/3600)
- `docs/decisions/2026-12-15-the-month-pager-window-is-clamped-to-the-supported-years.md`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/domain/logic/MonthWindow.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/presentation/components/calendar/MonthPager.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/presentation/components/calendar/MonthGridView.kt`
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/feature/calendar/presentation/components/calendar/MonthPagerBehaviourTest.kt`
