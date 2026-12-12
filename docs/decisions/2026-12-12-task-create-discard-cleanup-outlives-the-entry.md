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

Moving the clear onto the writer fixed the cancellation, but the screen still
left on the *request*. A clear that failed was logged and swallowed, so the
editor closed over a discarded draft that was still in the store, and the next
editor restored it — the very thing the discard promised would not happen.

## Idea

- Keep the ViewModel alive until cleanup finishes and delay navigation.
- Move ownership of the clear to the feature writer that already outlives the
  task entry, while keeping the existing `writeLock` ordering.
- Leave on the request and report the failure afterwards.

## Decision

Run the discard cleanup through the tasks feature's `TaskDraftWriter`. The
writer owns the coroutine; the ViewModel still owns the ordering through
`forgetPendingAutosave` and `writeLock`. The clear still removes the scoped
key, the explicit `draftKey`, and `TaskCreateDeps.DRAFT_KEY`.

The screen leaves on the *completion* of the cleanup, not on the request:

- `Discard` puts the editor in the `discarding` state, and a Back press is
  ignored while it is there.
- Every key is cleared, and the failures are collected instead of swallowed: a
  failure of one key says nothing about the others, so all of them are tried.
- A cleanup that succeeded emits `DiscardCompleted`, and the screen leaves on
  that event.
- A cleanup that failed leaves the editor open, shows the failure, and offers
  the retry. The retry clears every key again — the clears are idempotent.
- From the moment the person confirms the discard, the editor takes no more
  edits. The guard is at the door of the intent handler rather than in every
  branch: a branch that forgot it would write the thrown-away draft back into
  the store through the autosave, and the next editor would open it. The save
  is refused on the same grounds — a task that was just thrown away is not a
  task the person wants. While the cleanup runs, the screen shows what the
  cleanup is doing instead of the editor, so there is nothing on screen that
  takes an edit.

## Rationale

The invariant the discard owes is about the *next* editor: a discarded draft
must not come back. A guarantee that only holds when the store happens to be
reachable is not a guarantee, so the editor may not leave before the cleanup
has run — and it may not claim a discard that did not happen. Logging the
failure is not enough: the person has left the editor, and nobody is left who
could try again.

The writer is already a single, feature-owned singleton with an explicit
background scope, so the cleanup survives the entry's teardown as well — the
editor is not the only thing that keeps the discarded draft from coming back.

## Consequences

- Cancelling the ViewModel before or during cleanup no longer cancels the clear.
- Pending and in-flight autosaves still take turns with the clear under the same
  `writeLock`; cancellation cannot make one land after the clear.
- The editor stays on screen until the cleanup finishes, and stays on screen
  when it fails.
- A failed cleanup is a visible failure with a retry, not a logged one.
- An edit that arrives after the discard is refused instead of written: the
  field's push of the text the person threw away would otherwise put that text
  back into the store through the autosave.
- The feature depends on the existing task writer; no core draft abstraction or
  process-global scope is introduced.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/TaskCreateViewModel.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskDraftWriter.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/screen/TaskCreateScreen.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/DraftMviViewModel.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/tasks/TaskCreateDraftBehaviorTest.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/tasks/TaskCreateDiscardGuardTest.kt`
- gazon1/sing#3380
