---
title: "A running draft autosave is ordered, not cancelled"
date: 2026-11-30
status: accepted
tags: ["ui", "draft", "mvi", "concurrency"]
---

# A running draft autosave is ordered, not cancelled

Settles #3258: what happens when save/discard clears a draft while its autosave write is already running.

## Context

# 3256/#3257 closed the scheduled-write window: `forgetPendingAutosave` marks the cleared draft and the autosave collector skips a write that still carries it, under the same `writeLock`. That does not cover a write that has already entered `writeLock.withLock { autosave(...) }`: the clear waits on `writeLock`, the write completes, then the clear removes it. The store ends up correct, but the write is wasted, the clear waits, and a failure from that obsolete write is reported as `SaveFailed` to the user

The issue asked for a decision among three options: (a) cancel the running write, (b) keep ordering and accept the wait, or (c) bound the wait with a timeout.

## Decision

**Choose (b): keep ordering and accept the wait.** Do not cancel a running write and do not bound the wait in a way that lets clear proceed while the old write can still commit.

Add one refinement: once save/discard has begun clearing a draft, a failure from the already-running autosave for that draft is not reported through `onAutosaveError`. The write is no longer wanted, and the clear removes whatever landed.

## Rationale

The persistence boundary does not guarantee cancellation of an in-flight write.

- **Note editor writes** go through `NoteEditor.AutosaveContext.writeNote` to `NotesRepository.createWithContent/updateContent/createForTask/setOutgoingLinks`, implemented by `NotesRepositoryImpl` as Room writes inside `UnitOfWork.write`. These are suspend database operations; cancelling the caller does not prove that a late committed write cannot land after clear.
- **Task create draft writes** go through `DraftStore.save` and clear through `DraftStore.clear`. The inspected implementations (`DataStoreDraftStore`, `UserScopedDraftStore`, `FakeDraftStore`) expose no cooperative-cancellation/no-late-commit contract for an in-flight save.

Because cancellation cannot be proven safe, (a) would trade a clear user-visible defect for a harder resurrection/corruption window. (c) is worse: `BoundedRead` bounds only the waiter and leaves the read running in its own scope, so a timeout that lets clear proceed can let an obsolete autosave commit after clear — reopening the #3256 window.

The wait is the cost of preserving the no-resurrection invariant. It is the same `writeLock` that already serializes autosave and explicit save; it makes clear depend on a write it is about to erase, which is acceptable because the write has no safe interrupt point.

## Consequences

- `forgetPendingAutosave` acquires `writeLock`, adds the draft to `clearingDrafts`, then clears storage (rolling back the marker on clear failure). Because `writeLock` is FIFO, a clear waiting behind an already-running autosave runs before the collector's post-failure obsolete check, so the check can suppress an obsolete failure for that draft. The collector also keeps a `pendingFailureCheckDrafts` marker while a failed write waits for its obsolete check, and `open()` retains only those pending markers so it cannot erase an active clear marker in that window. Marker consumption on skip/write/superseded emission keeps historical markers from poisoning future autosaves of the same value.
- The autosave collector suppresses `onAutosaveError` only when the failed write is for the draft currently being cleared. It still reports failures for other drafts.
- Save/discard may wait behind an already-running autosave write. This is intentional, documented, and covered by tests.
- No `BoundedRead` timeout is added to the clear path. No cancellation API is added to `DraftStore`, `NotesRepository`, or the MVI runtime.

## Links

- Issue: https://github.com/gazon1/sing/issues/3258
- Parent epic: https://github.com/gazon1/sing/issues/3225
- Scheduled-write fix: https://github.com/gazon1/sing/issues/3256, https://github.com/gazon1/sing/pull/3257
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/DraftMviViewModel.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/core/ui/DraftMviViewModelTest.kt`
- `docs/decisions/2026-11-26-the-draft-keeps-one-value-and-one-snapshot.md`
