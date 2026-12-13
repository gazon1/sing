---
title: "Project Editor ignores user Back while saving"
date: 2026-12-12
status: accepted
tags: [projects, navigation, save]
issue: 3382
---

## Context

Project Editor sent both a user Back action and the programmatic
`NavigateBack` event after a successful save through one `guardedBack` callback.
While `saving` was true, that callback navigated back immediately. The same
branch made a user Back during a suspended save indistinguishable from the
successful-save exit, and it could tear down the ViewModel while its write was
still in progress.

The repository write does not offer a reliable cancellation-and-rollback
contract, so cancelling the save would not make leaving safe.

## Idea

- Ignore user Back until the save settles.
- Defer the Back request and navigate after the save.
- Cancel the save and leave, relying on the write path to roll back.

## Decision

Ignore a user-initiated Back while the Project Editor is saving. Keep the
Back guard and the programmatic post-save `NavigateBack` on separate callbacks.

On save success the ViewModel emits `NavigateBack`; the notification host calls
the programmatic navigation callback exactly once. On save failure the editor
stays open with the error visible, `saving` becomes false, and Back follows the
existing dirty/clean policy. A dirty failed save still asks for discard
confirmation; a clean editor leaves without a prompt.

## Rationale

The user's edits are the only copy of the pending change. Ignoring Back until
the save settles avoids both a cancelled write with an unknown persistence
outcome and a second navigation path for the same successful save. Separating
the callbacks makes the save event independent of the user's Back permission.

## Consequences

- Back does nothing while a create or update request is in flight.
- Save success always leaves through `onNavigateBack`, once.
- Save failure leaves the editor open and preserves the dirty guard.
- Dirty/clean Back behavior outside the in-flight case is unchanged.
- No generic editor guard, global navigation abstraction, or cancellation
  contract is introduced.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/projects/presentation/screen/ProjectEditorScreen.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/projects/presentation/viewmodel/ProjectEditorViewModel.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/projects/ProjectEditorViewModelTest.kt`
- gazon1/sing#3382
