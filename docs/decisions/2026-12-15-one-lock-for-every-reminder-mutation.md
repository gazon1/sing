---
title: "One lock for every reminder mutation"
date: 2026-12-15
tags: [reminders, sync, calendar, concurrency]
status: accepted
---

## Context

A reminder is two halves: a row in the database and an alarm in the OS. A change to one of
them is a change to the pair, and the pair only means something while both halves agree —
a row that names a moment no alarm will fire is a reminder that never arrives, and a live
alarm over a row that says something else delivers the reminder at a moment the user never
picked.

Three owners change reminders, and they used to hold three different locks:

- the task detail screen held a mutex of its own around its reminder writes;
- the Desktop scheduler held a mutex of its own around the `systemctl` calls;
- the calendar sync held neither.

Locks that do not overlap do not serialize anything. Two confirmed interleavings followed.

**The sync overwrote the user's change.** The sync read the reminder row, the user changed
the reminder in the task detail screen, and the sync went on to write its own row and arm
its own alarm over the user's. The user's choice was gone, and the row and the alarm could
describe different moments. The scheduler's mutex did not help: the repository write
happened outside it.

**The reminder was moved twice.** The task write — which is what makes the new due moment
known — happened *outside* the lock. A reminder the user wrote after that point already
accounted for the new due moment, and the move then shifted that row by the same delta a
second time, landing the notification a whole delta away from the moment the user picked.

The delivery had the same shape of problem: it acts on a row it did not write (it reads the
reminder that fired, shows it, and deletes it because a one-shot has been shown), and the
task detail screen edits the same row under the same id.

## Idea

1. **Keep the separate locks and order the calls.** The slot's mutex, the scheduler's mutex
   and the sync's own section would be taken in a fixed order.
2. **One lock per reminder, held for one mutation.** Every owner takes the same lock, and
   the whole change — read, stop, arm, write, compensate — happens inside it.
3. **One lock for the whole sync session.** Hold the lock while the import runs.

Option 1 does not fix the second interleaving: the task write is not a reminder write, and
it decides the delta the move applies. Ordering locks does not say which side of the write
the row read happens on. Option 3 serializes the import against the user's edits for the
whole session, which is far longer than any reminder mutation takes.

## Decision

**There is one lock: `ReminderMutationCoordinator`.** Every change to a reminder takes it —
the task detail screen, the calendar sync, the task deletion path, the delivery.

**The unit of serialization is one reminder, changed by one owner, from one snapshot of the
row.** The lock is taken before the row is read and released after the write — or after the
compensation — has finished.

**The lock order is coordinator → scheduler.** The scheduler's own mutex is always the inner
one. No path takes them the other way round: a scheduler call that reached back for the
coordinator would deadlock against a caller that holds the coordinator and waits for the
scheduler.

**The calendar sync takes the lock around the task write *and* the reminder move.** The task
write is what makes the new due moment known; a reminder written after that point already
accounts for the new moment, and moving it by the same delta would land it a delta too far.
The lock is taken only when the change actually moves the task — a rename does not touch
reminders and does not wait for one — and it is released after that one task's change. It
is not held for the whole sync session.

**The delivery retires a one-shot row under the same lock, and only if the row still says
what the fired reminder said** — the same fire moment and the same offset. A row that
changed in between belongs to whoever changed it.

**The lock is not reentrant and is process-local.** `Mutex` is not reentrant: a block that
holds the lock and takes it again waits for itself, so an owner that needs two steps takes
it once. The lock lives in one process: the Desktop `fire-reminder` unit runs in another
one, and a lock does not cross a process boundary. What crosses is the state the lock
protects, so the operations that run in another process re-read the row before they act on
it.

## Rationale

**Why one lock and not an ordered set.** The failure was never "the wrong order of two
locks" — it was that the row write and the arm were not in the same critical section as
the read that decided what to write. One lock makes the read, the decision and the write
one indivisible act, and it makes the set of owners explicit: every place that writes a
reminder has to take this lock, which is a rule a reviewer can check.

**Why the task write is inside the lock.** The delta the move applies is derived from the
task's due moment, and the reminder row the user writes is derived from the task's due
moment too. Both read the same fact, so they have to be ordered against each other. Putting
the task write inside the lock is what makes "the row the move reads is the row the user's
write produced" true.

**Why the delivery compares the row instead of trusting its snapshot.** A delivery that
runs in another process does not share the lock, so the lock alone cannot protect it. The
row is the only thing both processes can agree on: the fire moment and the offset it says
now are the facts that decide whether the row is still the one that fired.

## Consequences

- A reminder is changed by one owner at a time, from the row as it is when the lock is
  taken.
- The task detail screen no longer has a lock of its own. Two locks that do not overlap
  create the false impression of a shared serialization, and one of them is gone.
- The compensation for a failed move runs inside the lock, so it cannot race with the next
  owner.
- The lock is process-local, so the Desktop one-shot fire in another process is protected by
  the row comparison rather than by the lock. *(Amended: the Desktop now also takes a
  cross-process lock — see the amendment below.)*
- A new owner of reminders — a widget, a voice assistant, an import — has to take this
  lock. There is no second place to take it, and no way to take it in the wrong order
  without a deadlock.

## Amendment

The **process-local** part of this decision was superseded by
`docs/decisions/2026-12-15-the-desktop-reminder-lock-is-a-file.md`: on the Desktop the
coordinator now takes a cross-process lock as well, because the `fire-reminder` process
has its own mutex and a mutex does not cross a process boundary. The row comparison stays,
but it is the second line of defence — it protects the row, while the lock protects the
notification.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/ReminderMutationCoordinator.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/sync/GoogleTaskApplier.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/sync/ReminderMover.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskRemindersSlot.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/ReminderDelivery.kt`
- `docs/decisions/2026-12-15-a-reminder-move-writes-the-row-last.md`
- `docs/decisions/2026-12-15-the-desktop-reminder-lock-is-a-file.md`
- `docs/architecture/reminders-and-notifications.md`
