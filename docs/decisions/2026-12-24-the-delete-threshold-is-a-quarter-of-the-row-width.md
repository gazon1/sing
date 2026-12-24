---
title: 'The delete threshold is a quarter of the row width'
date: 2026-12-24
status: accepted
tags: ['tasks', 'ux']
issue: '#869'
---

# The delete threshold is a quarter of the row width

## Context

Swiping a task row to the left deletes it. The row dismisses when the drag
crosses a threshold, and the threshold was two fifths of the row's width.

Two fifths of the *width* is a quantity that grows with the screen: on a
phone in 360 dp it is ~144 dp, and on a tablet it is more. The platform's own
answer is a fixed distance — Material 3 dismisses at 56 dp — and a fixed
distance is a distance a user can learn.

The Maestro scenario `tasks/10-swipe-delete-undo` failed on the CI runner and
passed on a fast machine. The reason was not the row: Maestro's LEFT swipe
addressed to the row starts at the centre of the row and ends at 10% of the
screen width, so the gesture travels exactly 40% of the width — exactly the
threshold. The row therefore dismissed only when the host delivered the
gesture fast enough to fling it past the threshold. On the CI runner the
150 ms gesture took 1287 ms, the row snapped back undismissed, and the flow
failed (cause #869).

Measured on the API 36 emulator (2026-12-24), at the old threshold: a 150 ms
swipe dismisses the row, a 1500 ms swipe does not. The failure was a speed
dependence dressed up as a feature.

## Idea

A threshold the gesture sits *on* is a threshold the host decides. The
threshold has to be below the distance the gesture travels, so that the
gesture crosses it by distance.

## Decision

**The row dismisses at a quarter of its width.**

`SwipeableTaskRow` asks for `positionalThreshold = { it * 0.25f }` instead
of `{ it * 0.4f }` — ~90 dp on a phone in 360 dp, between the platform's 56 dp
and the old ~144 dp. The gesture the scenario makes travels 40% of the
width, so it crosses the threshold by 60% of the width and no host speed can
swallow it.

## Rationale

The gesture's distance is fixed by the tool, not by the app: Maestro's LEFT
swipe ends at 10% of the screen width, and a full-width row starts at 50%. So
the only lever that decides whether a slow drag deletes a row is the app's own
threshold, and a threshold at 40% makes deletion depend on the speed of the
host — a property nobody designs on purpose and nobody can test.

A quarter of the width is a deliberate drag on every screen size, and it is
close enough to the platform's own threshold that the behaviour matches what
the material the app is built with does. The haptic and the growing delete
icon that the row already shows while it is being dragged stay as they are:
the person sees the threshold being crossed before the row is gone.

The note in `config/docs/maestro-debt.yaml` for cause #869 keeps the cause as
a regression guard: the same assertion, on a slow host, has to stay green.

## Consequences

- A task row is deleted after a shorter drag than before. The undo offer is
  unchanged.
- The scenario passes on a slow host, which is what the CI runner is.
- The `SwipeableNoteRow` of the notes feature keeps its own threshold: this
  decision is about the task row.

## Links

- Issue #869 (the swipe regression guard)
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/components/list/SwipeableTaskRow.kt`
- `Maestro/flows/tasks/10-swipe-delete-undo.yaml`
- `config/docs/maestro-debt.yaml`
