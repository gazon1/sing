---
title: "The date labels reach the GenUI registry as data, not as a Compose call"
date: 2026-12-12
tags: [i18n, genui, compose, architecture]
status: accepted
---

## Context

The app formatted its dates in two places at once, and neither of them followed the
resource locale. `RussianDateFormatter.kt` named the months and the weekdays in
Russian inside the formatter itself, so an English device read "Пт, 30 окт 2026"
next to "Add date" and "Save". `LocalizedDateFormatter.kt` read the month and
weekday names from the bundle but not the *shapes*: a date has a word order, and
the word order was hardcoded in Kotlin.

Two callers decide how hard that is to fix.

`feature/genui/function/BuiltinFunctions.kt` calls the formatter from a function
registry. The registry is not a composable, and the GenUI ADR
(`2026-10-05-genui-catalog-as-contract.md`) requires those functions to delegate
to the app's existing formatter rather than duplicate formatting. A Compose
resource read cannot be made from there: `stringResource` is a `@Composable`
function, and a registry of plain functions cannot become one.

The agenda's state and the GenUI renderer both needed the same date shapes, so
the question was not "which formatter wins" but "how does the resource locale
reach code that is not a composable".

## Idea

**A Compose call in the registry.** Make the registry functions composable, or
read the resources with a suspending `getString` from wherever they are called.
The first makes a pure function depend on a composition; the second makes the
output of a function depend on when it was called and on which scope it was
called from — and it cannot be told which locale to read.

**A second canonical formatter.** Keep one non-UI formatter with the words
baked in and let the bundle follow it. That is what `RussianDateFormatter` was:
a protocol value that is Russian on every device.

**The words as data.** Read the bundle once, where a composition already exists,
and hand the result to the code that needs it as an ordinary value.

## Decision

The words and the shapes of the resource locale are one value — `DateLabels` —
read from the bundle by `rememberDateLabels()` and handed to whoever needs them.

`DateLabels` carries the month's names, the weekday names, the words for today
and tomorrow, the *patterns* (the word order of each shape) and the separator of
a list of dates. The patterns are resources, not Kotlin: `%1$s` is the weekday,
`%2$s` the day, `%3$s` the month, `%4$s` the year, `%5$s` the time, and a
language that writes its dates the other way round writes its own pattern.

The GenUI registry receives them through `A2uiFunctionContext.dateLabels`. The
surface that draws the template reads them from the bundle and passes them down;
`BuiltinFunctions` formats a date with them exactly the way the rest of the app
formats it, and the registry stays a registry of plain functions.

The month and weekday names are bundle *arrays*, not one key per name, because
their order is part of what they mean: the formatter reads them by position, so
a bundle that lists them in another order is a bundle that means another thing.

## Rationale

A value crosses the boundary where a call cannot. `DateLabels` is data, so the
registry — and any test — can hold one, and a test can say what a Russian device
reads without touching the process locale.

Keeping the patterns in the bundle is what makes the policy *one* policy. A
Russian bundle that says "%1$s, %2$s %3$s %4$s" and an English bundle that says
the same are two locales speaking one shape; a formatter that hardcoded the
order would have to be forked per language, which is the second parallel
formatter the change was meant to remove.

The arrays are what let the recurrence sentence and the recurrence picker name a
month the way the dates do: they read the same `month_short` array, so a month
is not named "Dec" in a date and "December" in the sentence about it.

## Consequences

- The resource locale reaches the GenUI registry explicitly and can be tested:
  the same function call with different labels produces different words.
- `formatRussian*`, `russianWeekdayHeaders` and `formatDateCount` are gone;
  there is no Russian-named date API left to migrate.
- A date shape that did not exist before needs a pattern in **both** bundles, or
  the parity check fails.
- The words of a language are a resource concern. A screen that wants a date in
  the app's language takes `DateLabels`; a screen that wants a *different*
  language has to say so, and there is no way to ask for one.
- `AgendaGroupLabels` (the agenda's section headers) is still English-only: it
  lives in the domain package and computes a label without a composition. It has
  no Russian literals and was outside the inventory of the change, so it was left
  as it is — a separate gap, not a regression.

## Links

- Issues #1634, #1636, #1820, #1700 in `gazon1/sing`.
- `docs/decisions/2026-10-05-genui-catalog-as-contract.md`
- `docs/decisions/2026-11-02-app-numbers-are-not-the-device-locale.md`
