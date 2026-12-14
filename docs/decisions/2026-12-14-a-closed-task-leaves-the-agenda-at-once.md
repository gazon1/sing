---
title: "A closed task leaves the agenda at once: the trash is where a finished task belongs"
date: 2026-12-14
status: accepted
tags: ["agenda", "tasks", "trash"]
---

# A closed task leaves the agenda at once: the trash is where a finished task belongs

## Context

The agenda lists the work that is left to do. A task that is closed is not
work any more, so it does not belong in that list — but the agenda kept
showing it: closing a task in the agenda only wrote the `completed` state, and
the row stayed where it was until the next refresh run moved it away.

The refresh run is where a finished task actually leaves: `CompletedTaskArchiver`
archives the completed tasks in bulk, so a closed task leaves the lists on its
own — at the next refresh, which may be a long time after the user closed it,
and never with a word about where the task went.

The delete path already does the opposite: a deleted task leaves the list at
once and the agenda offers an undo for it (the `undoable-delete` contract). The
close path had no such offer, so the user had no way back from a close that was
mistaken.

Two questions had to be answered before anything could be written:

- **Where does a closed task go?** It has to be a state every read already
  understands, or it stays in the other lists, in the search and in the counts.
  The trash (`archivedAt`) is exactly that state, and it is where the refresh
  run puts the same task anyway.
- **What does the undo reverse?** The close is the write the user made; the
  move to the trash is the consequence of it. An undo that only took the task
  out of the trash would bring a finished task straight back into the list —
  the state the move to the trash was meant to end.

## Idea

1. **Hide the closed task in the list.** A filter on the agenda's query: the
   row disappears, nothing is written, and the task is still everywhere else.
2. **Close the task and let the refresh run archive it.** The behaviour of
   today, with the delay made explicit: the row leaves at the next refresh.
3. **Close the task and move it to the trash at the moment of the close**, and
   offer an undo that restores it *and* opens it again.

## Decision

**Option 3.** Closing a task in the agenda closes it and moves it to the trash
in the same write, and the agenda offers an undo for the length of the undo
window. The undo restores the task out of the trash and reopens it, so the
task comes back the way it was before the close.

The write lives in `CompleteAndTrashUseCase`
(`feature/tasks/domain/usecase/CompleteAndTrashUseCase.kt`), which is the only
place that knows the order of the writes:

1. the close — the write that can be refused while a prerequisite is open;
2. the alarm cancellation — a task in the trash must not leave a live
   notification behind, so a failed cancellation stops the move;
3. the move to the trash (`softDelete`).

The outcome distinguishes three cases, and the caller acts on each of them
differently: `Trashed` (closed and moved), `Closed` (closed, but the move to
the trash failed — the task stays in the list, the failure is reported, and the
undo still has the close to reverse) and `Refused` (nothing was written — the
blocked-close question is asked, and no undo is offered, because an affordance
of recovery for a close that did not happen is worse than no affordance).

The offer of recovery follows the write, never the other way round. The
snackbar is driven by `AgendaUndoWindow`, which is also the only clock: the
offer is cleared when the window expires, and a failed reversal leaves the
offer addressable, because clearing it removes the only recovery path at the
exact moment the user needs it.

**The scope is the agenda surface.** The agenda is the surface that closes a
single task: the row's checkbox and the row's context sheet both dispatch the
agenda's intent, and both are covered by this decision. The task detail screen
has no completion action of its own — it shows a finished task, it does not
finish one. The one other write that finishes tasks is the closing of a
*project*, which completes the project's open tasks; that write is unchanged,
and the tasks it completes stay completed and live until the refresh run
archives them. The bulk close in the agenda follows the same rule as the
single one: the whole selection is closed, and the tasks that made it are moved
to the trash.

## Rationale

The trash is the one state that every read already understands. A task with
`archivedAt` is out of the way in every list, in the search and in the counts,
and the refresh run puts it there too — so this change makes the agenda agree
with the refresh run instead of contradicting it, and it does it now rather
than at the next refresh.

The undo has to reverse the *user's* write, and the user wrote a close. A
restore that left the task closed would put it back into the list of open work
finished — so the undo reopens it, and the task comes back exactly as it was.
That is also why the undo of a *delete* and the undo of a *close* are two
cases of one offer (`PendingUndo.Deleted` and `PendingUndo.Completed`): a
delete is reversed by a restore, a close by a restore and a reopen.

The order of the writes protects two invariants. The close comes first,
because it is the write that can be refused — a task whose prerequisite is
still open is not closed and nothing is written for it. The alarm is cancelled
before the move, because a task in the trash with a live alarm is a
notification about work the user cannot see, arriving with no way to act on
it.

## Consequences

- **A closed task leaves the agenda list at once**, in the single close, in
  the confirmed-blocked close and in the bulk close alike.
- **A completed task is no longer visible in the live lists** — it is in the
  trash, where the refresh run has always put it. Anything that counted the
  open tasks (the agenda's own counts, the statistics) sees one task fewer
  from the moment of the close rather than from the next refresh.
- **The undo window is the only way back**, and it restores *and* reopens. A
  task that stayed in the list because the move to the trash failed is still
  undoable: the undo has the close to reverse.
- **A refused close writes nothing and offers no undo.** The blocked-close
  question is asked, and the task is still open.
- **Closing a project still completes its tasks in place.** Those tasks stay
  completed and live until the refresh run archives them, so the bulk-archive
  sweep in the Archive screen still has something to take — but only from that
  path: a task completed in the agenda is already in the trash.
- **The delete path is unchanged**: `PendingUndo.Deleted` still reverses a
  delete with a restore, and the two offers share one window.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/usecase/CompleteAndTrashUseCase.kt`
  — the write and the three outcomes.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/agenda/presentation/viewmodel/AgendaCompletion.kt`
  — the close, the bulk close and the offer that follows them.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/agenda/presentation/viewmodel/AgendaUndoWindow.kt`
  — the offer and its window.
- `docs/architecture/screen-inspector.md` — the journey that shows a
  completion leaving the list.
