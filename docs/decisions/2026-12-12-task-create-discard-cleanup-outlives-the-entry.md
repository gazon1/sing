---
title: "Task Create discard cleanup outlives the navigation entry"
date: 2026-12-12
status: accepted
tags: [tasks, drafts, coroutines, navigation]
issue: 3380
---

## Context

Task Create discard used to clear its persisted draft from the ViewModel's own
scope. The screen sends `Discard` and immediately navigates back, so the entry's
teardown could cancel cleanup before it started or while `DraftStore.clear` was
suspended. A cancelled clear leaves the discarded draft restorable, and a
debounced autosave that was already on its way can put it back.

The write ordering already lives in `DraftMviViewModel.writeLock`.
`forgetPendingAutosave` adds the clear marker and clears the store under that
lock, so an in-flight autosave lands before the clear and a later autosave sees
the marker. A second, independent writer would break that ordering.

## Idea

- Keep the ViewModel alive until cleanup finishes and delay navigation.
- Move ownership of the clear to the feature writer that already outlives the
  task entry, while keeping the existing `writeLock` ordering.

## Decision

Run the discard cleanup through the tasks feature's `TaskDetailDraftWriter`.
The writer owns the coroutine; the ViewModel still owns the ordering through
`forgetPendingAutosave` and `writeLock`. The clear still removes the scoped key,
the explicit `draftKey`, and `TaskCreateDeps.DRAFT_KEY`.

A clear failure is logged with its key and leaves the draft in the store. The
editor does not pretend the clear succeeded, and the next editor can restore the
draft rather than silently losing it.

## Rationale

The writer is already a single, feature-owned singleton with an explicit
background scope. Using it for the one operation that must survive navigation is
smaller than adding a pending-navigation state and an error/retry UI to Task
Create, and it does not change the ordering that protects against autosave
resurrection.

## Consequences

- Cancelling the ViewModel before or during cleanup no longer cancels the clear.
- Pending and in-flight autosaves still take turns with the clear under the same
  `writeLock`; cancellation cannot make one land after the clear.
- A failed clear is an explicit logged failure, not a successful discard.
- The feature depends on the existing task writer; no core draft abstraction or
  process-global scope is introduced.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/TaskCreateViewModel.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskDetailDraftWriter.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/DraftMviViewModel.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/tasks/TaskCreateDraftBehaviorTest.kt`
- gazon1/sing#3380
