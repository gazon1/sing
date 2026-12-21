---
title: "The calendar names its weekdays in the bundle, and its tags stay English"
date: 2026-12-15
status: accepted
tags: [calendar, i18n, accessibility, testing]
---

## Context

The calendar's weekday headers were hardcoded English — `listOf("Mon", "Tue", …)`
in the month grid, `date.dayOfWeekShort()` in the week grid — and the overflow label
read `"+$count more"` in every language. A Russian phone saw an English week.

The bundle already holds the words: `weekday_short` (`Mon`…`Sun`, `Пн`…`Вс`) is
read by `rememberDateLabels()`, and the `+N` label is the only sentence the
calendar still kept in code.

The same labels are also test tags. `TestTags.calendarWeekdayHeader(label)`
builds `calendar_weekday_mon` from the label the header shows, and the Maestro
flows address `calendar_weekday_mon` and `calendar_weekday_sun`.

## Idea

1. Read the labels from the bundle — the words are the bundle's business, and
   `rememberDateLabels().weekdayHeaders` already exists.
2. Keep the tags as they are, by tagging the header with a stable key instead
   of with the word it displays.
3. Or localize the labels and let the tags follow: the tags become
   `calendar_weekday_пн` in Russian, and the flows have to learn a second
   spelling of the same control.

## Decision

1. **The month grid and the week grid name the weekday with the bundle's word**
   (`rememberDateLabels().weekdayHeaders`), and the overflow label reads
   `calendar_more_tasks` — "+N more" in English, "+N ещё" in Russian. The
   narrow week column still shows the bare "+N", because the word does not fit
   there and the count is the whole message.

2. **The tag of a weekday header stays the English key.** The month grid tags
   its headers `calendar_weekday_mon`…`calendar_weekday_sun` whatever the
   label says, so a Maestro flow addresses the same control in every language.
   The label is a word; the tag is an identity.

3. **The mini-calendar's two-letter headers stay as they are.** They are a
   separate, deliberately shorter vocabulary for a panel narrower than a week
   column, and they are not the header this decision is about.

## Rationale

**Why the tag does not follow the label.** A test tag is an address, not a
sentence. If the tag were the localized word, every flow would need a Russian
variant of every calendar selector, and the flows would break the moment the
bundle's wording changed. The tag's job is to survive the translation.

**Why the overflow label is in the bundle now.** The wide week column's overflow
label is a sentence the user reads; leaving it in code is the same defect the
weekday headers had. The narrow column's "+N" has no word in it and needs no
bundle.

**Why the mini panel is left alone.** It is a different widget with a
different width budget, and widening its vocabulary is a separate change. The
decision is about the grids whose headers this issue reports as wrapping.

## Consequences

- A Russian calendar says "Пн"…"Вс" and "+2 ещё"; an English one says
  "Mon"…"Sun" and "+2 more".
- The Maestro flows are unchanged: `calendar_weekday_mon` still addresses the
  Monday header in either language.
- The 2026-11-11 responsive-layout ADR's remark that the weekday and `+N`
  strings "remain the app's hardcoded English" no longer holds for the two
  grids; the broad commonMain string migration (#1635) still owns the rest of
  the app.

## Links

- Issue [#2737](https://github.com/gazon1/sing/issues/2737)
- ADR `2026-11-11-week-calendar-all-day-responsive-layout`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/presentation/components/calendar/MonthGridView.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/presentation/components/calendar/TimeGridView.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/presentation/components/calendar/TaskChip.kt`
