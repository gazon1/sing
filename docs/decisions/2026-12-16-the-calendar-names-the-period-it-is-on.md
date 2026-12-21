---
title: "The calendar names the period it is on"
date: 2026-12-16
status: accepted
tags: [calendar, ui, accessibility]
---

## Context

The calendar's bar names the period the calendar is on: "October 2026" in the
month view, "November 20, 2026" in the day view, "November 16 – 22, 2026" in
the week view.

The label was read off the month pager in **every** view:

~~~kotlin
val liveMonth = monthPager.window.monthForPage(monthPager.state.currentPage)
val liveHeaderLabel = liveMonth?.toLocalDate()?.let { headerLabel(it, loadedState.viewMode) }
~~~

The pager, though, belongs to the month view: the month grid is the only thing
that holds it (`MonthGridPagerEffects` lives inside `MonthGridView`, and the
grid is composed for `CalendarViewMode.MONTH` only). In the other views the
pager is not on screen and does not follow the anchor — it keeps the page the
month view left it on.

So: open the calendar in the month view, swipe to another month, switch to the
day view and move the day — and the bar named the month the pager was left on,
and in the day view it named the *first* of that month instead of the day that
was picked. The state, the grid and the bar named three different things.

## Idea

The pager's page is the month view's page. Reading it in the other views
borrows one view's state for another's label, and the borrowed state is stale
by construction: nothing keeps it in step with the anchor outside the month
view.

The alternative — keeping the pager in step with the anchor in every view —
makes every view responsible for the pager's position. The pager exists to
swipe between months; the day, week and four-day views do not swipe between
months at all, and their navigation is in days and weeks. Making them move a
month pager they do not show is responsibility mixed into a view that has none.

## Decision

**The pager-derived label belongs to the month view.** `CalendarContent`
overrides the state's `headerLabel` with the pager's page **only** when the
view mode is `MONTH`; in every other mode the override is `null` and the bar
uses the state's own `headerLabel`, which the ViewModel computes from the
live anchor.

The live label inside the month view is kept: the bar follows the page the
user drags through, without a ViewModel round-trip per frame.

The rule is one line, and it is a rule about *ownership*: the month view's
label comes from the month view's pager, and every other view's label comes
from the state every view already has.

## Rationale

**Why not sync the pager in the other views.** The pager is not on screen in
the other views, so its position is not a fact anybody can see, and keeping it
in step is work whose only effect is to make the borrowed label less stale.
The state already knows the anchor, and the anchor is what the other views
show.

**Why the month view keeps the live label.** While the user drags, the page
under the finger is not the settled page yet, and the bar that waits for the
settle names the month the user has already left. The live label follows the
page the user is dragging through, which is what the finger is on.

**Why the state stays the source of truth outside the month view.** The
state's `headerLabel` is computed from the anchor by the same function the
tests use, so the bar names the period the grid shows in every view: the day
view names the day, the week view names the week, the four-day view names the
four days.

## Consequences

- The bar names the period the calendar is on, in every view.
- The month view's bar follows the page under the finger while it is dragged.
- The pager's position is the month view's business; the other views do not
  move it and do not read it.
- A test asserts the rendered text of the bar, not the value of a variable.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/presentation/screen/CalendarContent.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/presentation/components/calendar/CalendarTopBar.kt`
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/feature/calendar/presentation/screen/CalendarHeaderModeTest.kt`
- `docs/decisions/2026-12-16-the-month-pager-has-a-window-of-its-own.md`
