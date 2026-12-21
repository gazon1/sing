---
title: "A cancelled move is repaired before the cancellation propagates"
date: 2026-12-15
tags: [reminders, sync, calendar, coroutines]
status: accepted
---

## Context

The move of a reminder is three acts on two halves of one reminder: cancel the old alarm,
arm the replacement, write the row. Ordinary failures were compensated for: a refused arm
puts the previous alarm back, a failed write drops the new alarm and restores the previous
one.

A **cancellation** is not an ordinary failure, and it was not compensated for at all.
`runCatchingResult` deliberately lets `CancellationException` through instead of turning
it into a `Result.failure`, because in a suspend function the cancellation is the mechanism
that aborts the coroutine. So the compensation, which runs *after* the failed act, never
ran: the next suspension point threw first.

Two confirmed losses followed.

**The old alarm was gone and nothing replaced it.** The old alarm was cancelled and
confirmed; the sync was cancelled while the replacement was being armed; the row kept the
old `fireAt`, and no alarm was armed for it. The reminder was in the database and would
never fire — and nothing said so.

**The row and the alarm disagreed.** The replacement was armed, then the sync was cancelled
during the row write. A cancelled write is not a write that did not happen: the row may
have committed before the cancellation reached the caller. The row and the alarm could then
describe different moments, and the delivery reads the row by id without checking its
`fireAt` against the alarm that fired — so the alarm could deliver the reminder at a moment
the row does not name.

## Idea

1. **Catch the cancellation and compensate like any other failure.** Treat it as an
   ordinary error: report the import as failed and carry on.
2. **Catch the cancellation and rethrow it after the compensation.** The repair runs, and
   then the cancellation propagates as it should.
3. **Do nothing special.** Let the cancellation abort the coroutine and accept the loss.

Option 1 turns a cancelled sync into an ordinary import failure and continues the
cancelled coroutine — the coroutine is already gone, so the "repair" would race with
whatever comes next, and the caller would be told the import failed for a reason that has
nothing to do with the import. Option 3 is the defect.

## Decision

**The whole segment after the confirmed cancellation of the old alarm is wrapped in
explicit cancellation-aware compensation.** A `CancellationException` there is not an
ordinary error and does not become one.

**The repair runs in `withContext(NonCancellable)`.** The coroutine that would have run it
is gone; a repair that needs a suspension point cannot wait for permission.

**The row is the source of truth, and it is read again.** A cancelled repository operation
is not a repository operation that did nothing: the row may have committed before the
cancellation reached the caller. The repair reads the row and decides from what it says:

- the **new** row is there → the alarm for the new moment is the one that belongs to it, so
  it is armed;
- the **old** row is there → the old alarm is the one that belongs to it, so the alarm that
  may be armed (the new one) is stopped first, and only a *confirmed* stop allows the old
  one to be armed;
- **no** row → nobody's reminder any more, so no alarm may deliver it: the alarm is stopped
  and nothing is armed.

**The alarm that may be armed is reconciled before anything is armed.** Arming over an
alarm the platform could not confirm stopped would leave two alarms for one reminder, and
the one that fires first delivers the reminder at a moment the row does not name. So an
unconfirmed stop means no alarm is armed, and the fact is reported rather than papered over
with a second alarm.

**A failed repair is attached to the original `CancellationException` as a suppressed
error.** The cancellation stays the reason the import stopped; the failed repair is a fact
about the repair. The original cause is never replaced.

**The original `CancellationException` is always rethrown.** A cancelled sync is not an
ordinary import failure, and the cancelled coroutine does not continue.

## Rationale

**Why the row is read again rather than inferred.** The two halves of the reminder are
written by two different systems, and a cancellation can land between them in either
direction. Inferring the state from what the code was doing when it was cancelled would
guess; reading the row reads.

**Why the repair is not allowed to arm a second alarm.** The failure this whole path
exists to prevent is a live alarm delivering a reminder at the wrong moment. A repair that
arms without confirming the stop replaces that failure with a second copy of it.

**Why the repair's failure is suppressed rather than thrown.** Throwing it would replace
the reason the import stopped — the cancellation — with a fact about the repair. The
caller that cancelled the sync needs to see the cancellation; a crash reporter needs to
see that the repair did not work, which is what the suppressed exception is for.

**Why the repair runs under `NonCancellable` even though it holds the lock.** The repair
has to finish before the lock is released: a half-repaired reminder that another owner
then changes is exactly the interleaving the lock exists to prevent.

## Consequences

- A cancelled sync no longer leaves a reminder that can never fire, nor an alarm over a
  row that says something else.
- The repair runs under the same lock as the change it repairs, so the row it reads is the
  row as it is — not a snapshot another owner may replace.
- A cancelled write is treated as "possibly committed", which means the repair path has to
  handle a committed row as well as an uncommitted one.
- The `ReminderRepository` port gained an owner-scoped `get(id, userId)`: the repair has to
  read the row of the profile the reminder belongs to, whichever profile is active.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/sync/ReminderMover.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/sync/GoogleTaskApplier.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/domain/port/ReminderRepository.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/calendarSync/sync/GoogleTaskApplierReminderMoveTest.kt`
- `docs/decisions/2026-12-15-a-reminder-move-writes-the-row-last.md`
- `docs/decisions/2026-12-15-one-lock-for-every-reminder-mutation.md`
- `docs/architecture/reminders-and-notifications.md`
