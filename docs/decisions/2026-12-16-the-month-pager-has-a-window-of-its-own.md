---
title: "The month pager has a window of its own"
date: 2026-12-16
status: accepted
tags: [calendar, paging, ui]
---

## Context

The month pager's page index means a month only relative to something. It was
relative to the *anchor* — the month the calendar is on — and the anchor is
what the calendar changes when the user swipes:

```kotlin
LaunchedEffect(state.settledPage, anchorYearMonth) {
    val settledMonth = yearMonthForPage(anchorYearMonth, state.settledPage)
    if (settledMonth != null && settledMonth != anchorYearMonth) {
        onMonthPageChanged(settledMonth)
    }
}
```

So a swipe to page 121 was read as "the month after the anchor", the anchor
moved to that month, and the very same page 121 now meant the month after the
*new* anchor. The effect read it again, committed that month too, and the
months walked away on their own — one commit per commit — until the window ran
out of the supported years. The header, which named the page the pager was on,
showed the month after the one the user had chosen.

`rememberPagerState(initialPage = …)` does not re-initialise an existing
`PagerState`, so a changed anchor did not even move the pager: it changed what
the pager's pages *meant* under the pager's feet.

## Idea

Two ways out.

1. **The window follows the anchor, and the pager is re-anchored with it.**
   Every commit moves the window and the pager's page index with it, so the
   index has to be re-interpreted — and the re-interpretation is exactly what
   caused the cascade. Making it atomic means changing the page and the window
   in the same frame, which Compose's pager does not offer: the page moves in a
   measure pass, the window moves in a composition.
2. **The window is the pager's own.** The window says which month each page
   holds, and it does not move when the anchor changes. The anchor and the
   window agree because the calendar keeps them in agreement, not because one
   is derived from the other.

## Decision

**The pager owns its window; the anchor does not.** `MonthWindow` (domain) is
the mapping from a page index to a month, built around a *base* month with a
reach of `span` months on each side. `MonthPager` (presentation) holds the
window and the `PagerState` together, and the window is created once — around
the month the calendar opens on — and moves only when it is re-anchored on
purpose.

Three rules keep the two in agreement:

1. **A settled page commits one month.** The settled page is read in the
   window, and the commit is deduped against the last committed month. One
   swipe, one commit, one month.
2. **An anchor the pager is not showing moves the pager.** When the anchor
   names a month the window holds, the pager goes to that page; when the month
   is out of the window's reach, the window is re-anchored on the month first
   and the pager follows it to the new page.
3. **A window at its edge moves on.** A user who swipes to the last page of the
   window would have nowhere to swipe to next, so the window is re-anchored on
   the month the user reached, which leaves the month on screen and gives the
   next swipe room.

The window's reach is still `span = 120` months on each side, clamped to the
supported years — the clamping of the previous decision stands; only the owner
of the window changed.

## Rationale

**Why the window and not the anchor.** The anchor answers "which month is the
calendar on", and the window answers "which month is this page". They are two
different questions, and the bug came from answering the second one with the
first. As long as the anchor moves the window under the pager, every commit
redefines the page the user has just reached, and the effect that reads the
settled page cannot tell "the month the user chose" from "the month after it".

**Why the window moves only on purpose.** The window has to move sometimes: a
month outside its reach cannot be shown otherwise. But a move that is *not*
planned — the window sliding under the pager because the anchor changed — is
indistinguishable, to the reader of the settled page, from the user having
swiped once more.

**Why re-anchoring is centred.** Re-anchoring the window on a month puts that
month in the middle of the window, so the pager has room on both sides and the
month keeps the page the pager is on. The re-anchor moves the window *and* the
pager to the new page of the month being shown, so the grid and the header
agree on the month throughout.

## Consequences

- The header names the month on screen, and the committed month is that month.
- A swipe commits exactly one month; the months no longer walk away on their
  own.
- The window's base is the month the calendar opened on, so the pager reaches
  ±120 months from there and moves on when the user walks to the edge.
- `MonthGridView` takes a `MonthPager` instead of a `PagerState`; a caller that
  hoists the pager's state hoists the pair.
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
