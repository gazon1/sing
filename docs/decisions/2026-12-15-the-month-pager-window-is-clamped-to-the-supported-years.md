---
title: "The month pager's window is clamped to the years the calendar supports"
date: 2026-12-15
status: superseded
superseded-by: 2026-12-16-the-month-pager-has-a-window-of-its-own
tags: [calendar, domain, paging, dates]
---

## Context

`YearMonth` refuses to exist outside 1900..2200: its constructor throws for a
year outside that range. The month pager, on the other hand, was built as a
fixed 240-page window around its anchor — `yearMonthForPage(anchor, page)`
added `page - span` months to the anchor and constructed a `YearMonth` from the
result.

Near the edges of the supported domain that arithmetic leaves the domain. For
an anchor at 1900-01 the first page asked for 1890-01, and for an anchor at
2200-12 the last page asked for 2210-12: both throw. `monthPageRange` had the
same unbounded arithmetic and did not agree with the pager about which months
existed.

So the pager had two contracts — "the window is ±120 months" and "the year
must be between 1900 and 2200" — and near the edges only one of them could be
satisfied.

## Idea

Two ways out.

1. **Widen the supported years.** The calendar would then be able to show any
   month, and the pager's arithmetic would always be inside the domain. But
   the supported range is a product contract, not an implementation detail:
   `YearMonth` states it, and the issue that asked for this work explicitly
   forbids widening it.
2. **Clamp the window to the supported years.** The pager offers fewer pages
   near the edges instead of pages that map to a month the calendar cannot
   show, and every helper that maps between a page and a month works inside
   that one clamped window.

## Decision

1. **The supported domain is `SUPPORTED_FIRST_MONTH` (1900-01) to
   `SUPPORTED_LAST_MONTH` (2200-12), inclusive, and it is the domain every
   month helper works in.** `monthPageRange(anchor, span)` clamps its two ends
   to it; `monthPageCount(anchor, span)` is the size of that clamped range;
   `yearMonthForPage(anchor, page)` and `pageForYearMonth(anchor, month)`
   agree with it.

2. **Page 0 is the first month of the clamped window.** The pages are the
   window's months in order, so no two pages share a month and no month is
   skipped. For an anchor well inside the domain the window starts `span`
   months earlier, which puts the anchor's own month on page `span` — the same
   place the old fixed window put it.

3. **A target outside the window is `null`, not an exception.**
   `yearMonthForPage` returns `null` for a page the pager does not expose, and
   `pageForYearMonth` returns `null` for a month the window does not contain. A
   caller that wants to reach such a month has to re-anchor first.

4. **The pager derives its page count from the anchor instead of taking it as a
   parameter.** `MonthGridView` asks the domain for the count and renders
   nothing for a page that maps outside the window.

## Rationale

**Why clamping and not widening.** The supported range is what the rest of the
app promises; widening it to make a pager's arithmetic convenient would push
the cost of that convenience onto every other consumer of `YearMonth`.

**Why the window is the contract.** The bug was a disagreement between two
helpers about which months existed. Making one clamped window the single
source of truth — the range, the count, the page mapping and the inverse —
removes the possibility of the disagreement rather than fixing one instance of
it.

**Why `null` rather than a thrown error.** The pager is a UI that renders
whatever page it is given. A page outside the window is not a programming
error; it is a page that has no month. Returning `null` keeps the invariant
"every returned `YearMonth` is within 1900..2200" true by construction.

## Consequences

- Near 1900-01 and 2200-12 the pager offers 121 pages instead of 241 — the
  missing side is simply not there. In the middle of the domain the window is
  unchanged (±120 months).
- `yearMonthForPage` and `pageForYearMonth` are now nullable; their callers
  handle a missing month by rendering nothing or refusing the jump.
- `MonthGridView` no longer takes a `pageCount`; it takes the anchor and asks
  the domain. The `PagerState` it creates is sized by that count.
- The mini-calendar's long-range jumps re-anchor the pager, which is still the
  only way to reach a month outside the current window.

## Links

- Issue [#3600](https://github.com/gazon1/sing/issues/3600)
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/domain/logic/CalendarDateMath.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/presentation/components/calendar/MonthGridView.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/calendar/CalendarDateMathTest.kt`
