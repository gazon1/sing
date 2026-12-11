---
title: "The built-in views are listed in one place"
date: 2026-12-11
status: open
tags: [agenda, navigation]
---

# The built-in views are listed in one place

## Context

The app has a set of built-in views of the tasks: today, upcoming, overdue,
blocked, stagnant, the tasks in progress and the follow-ups. Each of them is a
preset - an `AgendaDefinition` built by `AgendaPresets` - and each of them was
reachable by a route of the agenda graph.

But the routes were scattered. The tab bar carried two of them, the Statistics
health drill-down carried three more, and the remaining two had no route at
all: `AgendaPresets.byInProgress()` and `AgendaPresets.byFollowUp()` existed,
were named in the selector catalogue and in the task vocabulary, and nothing in
the app could open them. The views a person could reach depended on which part
of the app they happened to be standing in.

## Decision

The built-in views are listed in one place, and every one of them is a route.

- `AgendaStartRoute` gains `InProgress`, `FollowUps` and `SmartLists`. The two
  first ones carry the presets that had no caller; the third is the screen that
  lists the views.
- `SmartLists` is a catalogue (in the agenda's navigation package) of the
  built-in views: an id and the route the view opens. The screen renders the
  catalogue and opens the route of the row that was tapped. The catalogue is
  the only place that names the set, so a test can ask that every entry opens a
  route of its own.
- A smart list opens as a top-level `AppDestination.AgendaGraph`, not as a push
  onto the graph's own stack. The navigation policy resolves that to a tab switch
  for the two tabs and to a push for the drill-downs, and both keep the way back.
- The screen is reached from the agenda's overflow menu, next to the saved views
  it sits beside: the saved views are the ones the user made, the smart lists are
  the ones the app offers, and the two are told apart by their glyphs - a list and
  a grid.

## Rationale

A view that has no route cannot be reached, and a set of views that is spread
over three different surfaces is a set nobody can remember. The catalogue makes
the built-in views the app's own answer to the question of what can be looked
at, and it gives the two orphan presets a caller - the defect
`scripts/find-unwired-surfaces.py` reports is the same defect a person feels:
the feature is implemented, tested, and unreachable.

The routes were added rather than the presets being reused in place. A preset is
what a view *is*; a route is how it is *reached*, and the two questions have been
answered separately all along - the tab bar and the drill-downs both reach views
by their routes.

## Consequences

- The in-progress and follow-up presets are wired: `AgendaStartRoute.InProgress`
  opens `AgendaPresets.byInProgress()`, and `AgendaStartRoute.FollowUps` opens
  `AgendaPresets.byFollowUp()`.
- The agenda's route handling grew three members, so every exhaustive `when` over
  `AgendaStartRoute` - the destination's title, its glyph, the shell's button,
  the stable content key - names them. A route added later cannot fall back onto
  a catch-all.
- The smart lists screen draws no shell button: it is a list of views, not a list
  of tasks, and it owns nothing a task could be created in.
- The names of the lists live in both resource bundles, so the list is readable
  on a Russian device - the parity gate holds the two bundles to the same keys.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/agenda/presentation/nav/SmartLists.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/agenda/presentation/screen/SmartListsScreen.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/nav/AgendaStartRoute.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/agenda/presentation/nav/SmartListsTest.kt`
- `scripts/find-unwired-surfaces.py`
