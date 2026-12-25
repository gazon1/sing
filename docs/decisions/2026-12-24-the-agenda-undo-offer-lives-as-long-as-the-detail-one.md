---
title: 'The agenda undo offer lives as long as the detail screen one'
date: 2026-12-24
status: accepted
tags: ['agenda', 'ux', 'maestro']
issue: '#2723'
---

# The agenda undo offer lives as long as the detail screen one

## Context

Swiping a task row away deletes it and offers an undo in a snackbar. The
offer is the only way back from that delete, and it used to live five
seconds (`AgendaViewModel.UNDO_WINDOW_MS`).

Five seconds is shorter than the tap that answers it. On a loaded host a
single Maestro tap costs three to nine seconds — the element lookup and the
wait for the app to settle are both slow — and ADR
`2026-11-26-the-undo-offer-outlives-the-tap.md` raised the *detail* screen's
undo offer from four seconds to ten for exactly that reason. The agenda's own
offer was left at five, and the two offers now answered the same question
with different lifetimes.

The consequence was measured on the API 36 emulator (2026-12-24) on the flow
`Maestro/flows/tasks/10-swipe-delete-undo.yaml`: the swipe dismissed the row
(`SwipeableTaskRow`'s threshold, cause #869), the undo offer appeared, and
the tap on it arrived after the window had closed. The tap landed on nothing,
the task stayed deleted, and the row never came back — the failure the cause
registry records as `Assertion is false: id: task_item_buy_milk is visible`
(issue #2723, accepted debt).

The same flow's own steps tell the story: from the swipe to the tap the
scenario spent 8.2 s on the local emulator, of which the tap alone was 2.7 s
and the swipe 3.8 s. The window was five.

## Idea

- **A.** Give the agenda's undo offer the same ten seconds the detail
  screen's offer has.
- **B.** Keep five seconds and make the flow tap faster.
- **C.** Keep five seconds and let the flow retry until the host is quiet
  enough.

## Decision

**A.** `AgendaViewModel.UNDO_WINDOW_MS` is ten seconds.

## Rationale

The lifetime of an undo offer is a product promise, and the promise was
inconsistent: the app answered the same question — "may I take this back?" —
with ten seconds on one screen and five on another. A user who learned the
detail screen's ten seconds was given less on the agenda, and the flow that
proves the undo could not reach it.

B optimises the measurement instead of the defect, and C makes the suite's
green depend on the machine — the same two arguments ADR
`2026-11-26-the-undo-offer-outlives-the-tap.md` weighed and settled for the
detail screen. The defect is in the product's promise, so the product is
where the fix belongs: a test cannot grant the user more time to undo a
delete.

## Consequences

- The agenda's undo offer now lives ten seconds, like the detail screen's.
- The offer is still bounded: the countdown closes it, and a closed window
  issues no write at all (the `undo after the window expired restores
  nothing` test).
- A test now pins the promise: the offer is still addressable after nine
  seconds, so a later "make the undo quicker" change has to say out loud
  that it is making the undo unreachable again.
- The cause #2723 stays registered until the flow proves itself green on a
  slow host.

## Links

- ADR `2026-11-26-the-undo-offer-outlives-the-tap.md`
- ADR `2026-11-26-the-undo-offer-outlives-the-tap.md`'s guard test:
  `shared/src/jvmTest/kotlin/com/singularity/todo/arch/UndoOfferDurationTest.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/agenda/presentation/viewmodel/AgendaViewModel.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/agenda/presentation/viewmodel/AgendaViewModelTest.kt`
- `Maestro/flows/tasks/10-swipe-delete-undo.yaml`
- `config/docs/maestro-debt.yaml` (cause #2723)
