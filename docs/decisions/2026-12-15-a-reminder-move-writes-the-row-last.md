---
title: "A reminder move writes the row last"
date: 2026-12-15
tags: [reminders, sync, calendar]
status: accepted
---

## Context

`GoogleTaskApplier.moveReminders()` moved a reminder in two acts, in this order:

1. `reminderRepository.upsert(shifted)` — the row was rewritten to the new `fireAt`;
2. `reminderScheduler.cancel(...)` followed by `reminderScheduler.schedule(shifted)` —
   the alarm was stopped and re-armed.

Both halves of a reminder — the row and the alarm — have to agree, and this order could
leave them apart in two confirmed ways.

**The cancellation was unconfirmed.** The old alarm may still be armed, while the row
already says the new time. `ReminderDelivery.fire()` reads the row by id and never checks
that the row's `fireAt` is the moment the firing alarm was armed for — so the old alarm
would deliver the reminder at the *old* moment, before the time the user chose.

**The re-arm failed.** The cancellation was confirmed and the new alarm was refused — a
raced past-due arm, for instance, raises `ReminderNotArmedException` on both backends.
The row already held the new `fireAt` and no alarm would ever fire at it, while the old
alarm was already gone. The reminder was, in effect, deleted in two steps.

Both were silent: the sync counted the reminder as moved, and the user was told nothing.

## Idea

1. **Keep the row write first and compensate afterwards.** Write the new time, and if the
   alarm cannot be armed, write the old time back.
2. **Keep the row write first and ignore the failure.** Report the failure, but leave the
   new time in the row and let the next re-arm fix it.
3. **Order the acts so the two halves cannot disagree.** Cancel and confirm, arm the
   replacement, and only then write the row — compensating by putting the previous alarm
   back whenever a later act fails.

Option 1 needs a second write to undo the first, and the window between them is exactly
the window in which the two halves disagree. Option 2 leaves the row naming a time no
alarm will fire — a reminder the UI claims exists and that can never arrive.

## Decision

**A move is three acts, in this order, and each failure has one compensation.**

1. **Cancel the old alarm, and require the confirmation.** An `Unconfirmed` outcome means
   the old alarm may still be live: a replacement armed over it would leave two alarms for
   one reminder, and the row must keep the old time — the old alarm, if it fires, fires at
   the old time. The move is abandoned; nothing is written, nothing is armed.
2. **Arm the replacement, before the row.** A row that says a time no alarm will fire is a
   reminder that never arrives, and the row write is the cheap, reversible half — the arm
   is not. If the arm is refused, the row keeps the time it had and the previous alarm is
   put back.
3. **Write the row, last.** The row is written only once the alarm exists. If the write
   fails, the new alarm is dropped and the previous one restored.

**A reminder that did not move is not counted as moved.** `remindersMoved` tells the sync
engine that the reminders follow the task. A reminder whose row was rewritten but whose
alarm was not re-armed does not follow the task, and counting it would make the counter
report a success that did not happen.

**The compensation is best effort, and it is not fatal.** The previous moment may be in
the past by the time the move is attempted — the task moved earlier — and both schedulers
refuse a past-due arm. A failure to put the previous alarm back is logged rather than
raised: a row whose alarm is missing is recoverable by the next re-arm, while an
exception here would abandon the rest of the import and the task edits already applied.

## Rationale

**Why the row is written last.** The row is the half that is cheap and reversible — it is
one write, and the previous value is known — while the alarm is the half the platform
owns. Writing the reversible half last means that a failure of the expensive half never
has to be undone, and that a failure of the cheap half can be undone by a single write.

**Why an unconfirmed cancellation aborts the move.** The delivery reads the row by id and
does not compare its `fireAt` against the alarm that fired, so a row that already says
the new time would let a still-live old alarm deliver the reminder early. Aborting keeps
the row and the possibly-live alarm in agreement, and the reminder stays where the user
put it.

**Why a move that lands in the past is not a move.** Both schedulers refuse to arm a
past-due alarm — a moment that has passed cannot produce a notification. The refusal is
an exception, not a silent no-op, so the compensation runs: the row keeps the time it had
and the previous alarm is put back. The reminder survives the move instead of being
rewritten to a time that can never fire.

## Consequences

- A calendar sync that moves a task's time can no longer leave a row that names a time
  no alarm will fire, nor a live old alarm over a row that says something else.
- `remindersMoved` counts only complete moves: row **and** alarm.
- A move that lands in the past leaves the reminder at its old time rather than dropping
  it — the reminder is not lost, and the next re-arm decides what happens to a moment
  that has passed.
- The sync path needs a scheduler that distinguishes a confirmed cancellation from an
  unconfirmed one, which is what `ReminderCancelOutcome` provides.
- The scheduler fake has to model the same distinction, or every test of this contract
  would pass against a fake that asserts the opposite of what the outcome reports.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/sync/GoogleTaskApplier.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/ReminderScheduler.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/test/fakes/FakeReminderScheduler.kt`
- `docs/decisions/2026-12-15-a-desktop-cancellation-reports-what-it-confirmed.md`
- `docs/architecture/reminders-and-notifications.md`
