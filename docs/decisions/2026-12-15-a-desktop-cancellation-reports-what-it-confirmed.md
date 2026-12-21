---
title: "A Desktop cancellation reports what it confirmed"
date: 2026-12-15
tags: [reminders, desktop]
status: accepted
---

## Context

`JvmReminderScheduler.cancel()` called `stopUnit()`, which **ignored** the exit codes of
both `systemctl stop` calls and returned normally. A missing unit (systemd exit 5), an
unreachable manager (exit 1) and a refused stop all looked identical — nothing. So a
cancellation could report success while the unit was still armed, and nothing in the
system could tell the difference.

Two more facts made it worse:

- `cancel()` gated on `armable`, the conjunction of the scheduling capability and the
  delivery capability. A unit armed while notifications were healthy became **unstoppable**
  once the notifier stopped working: the alarm outlived the reminder it was armed for.
- `stopUnitOrThrow()` — used on the re-arm path — already distinguished the cases, but
  with `error(...)` rather than a value, and `cancel()` needed a different contract from
  it (the two are called from cleanup paths, where a throw makes the cleanup impossible).

## Idea

1. **Make the cancellation throw.** An unconfirmed stop is an error, and errors should be
   raised.
2. **Make the cancellation silent but careful.** Keep the return type, but check the exit
   codes internally and log what could not be confirmed.
3. **Give the cancellation a vocabulary.** Let the port say "stopped", "was never there" and
   "nobody knows", and let each caller decide what that means for it.

Option 1 makes every cleanup path fail on a host whose manager is unreachable, and a
cleanup that always fails makes the operation it cleans up after impossible: the user could
never delete a task whose alarm the platform stopped tracking. Option 2 keeps the lie in
the API: the caller still cannot tell a confirmed cancellation from an unknown one.

## Decision

**1. The port reports what it achieved.** `ReminderScheduler.cancel` and
`cancelByTask` return a `ReminderCancelOutcome`:

| What was observed | Outcome |
|---|---|
| both `systemctl stop` calls exited 0 | `Cancelled` |
| a stop failed and `is-active` says inactive (3) or no such unit (4) | `Cancelled` — idempotent success |
| a stop failed and `is-active` says active (0) | `Unconfirmed` — the unit may still be armed |
| a stop failed and the manager did not answer (1, or the timeout sentinel) | `Unconfirmed` — unknown state |

`cancelByTask` aggregates pessimistically: one unconfirmed alarm makes the whole call
unconfirmed, because a caller that learns about one unconfirmed alarm learns about all of
them.

**2. A cancellation never throws.** It runs on cleanup paths — deleting a task, dropping a
due date, rolling back a failed schedule. `Unconfirmed` carries a reason string so the
fact is diagnosable from a log line, not only from the fact that something failed.

**3. The two capabilities are read separately.** The cancellation needs a reachable user
manager, not a working notifier: `schedulingAvailable` is what `cancel`/`cancelByTask`
read, and the conjunction is only what arming a reminder needs.

**4. The two halves of the reminder state are separated.** The OS alarm and the reminder row
are owned by two different systems. Deleting the row is safe even when the alarm's fate is
unknown — a stale alarm that fires afterwards finds no row and shows nothing — so a
cleanup error never blocks the deletion. Re-arming is **not** safe on an unconfirmed
cancellation: a second timer for the same reminder would be armed over a possibly-live
first one, so the calendar-sync path refuses to arm in that case.

## Rationale

**Why a type and not a boolean.** A boolean cannot say "the alarm was never there" apart
from "the alarm was stopped", and neither is the same as "the platform would not answer".
The three are different facts with different consequences, and the difference is the whole
point of the type.

**Why `Unconfirmed` is not an exception.** The exception is right on the *re-arm* path —
arming a second timer over a live first one is a bug — and wrong on the *cleanup* path,
where the alarm's fate does not change what the user asked for. One type cannot be both, so
the port returns a value and each caller decides: cleanup proceeds and logs, re-arm refuses.

**Why missing unit and unknown state are different.** `systemctl stop` exits 5 for a unit
that was never loaded, and a manager that cannot be reached also fails the stop. Only an
`is-active` query separates them, and only its own answer — 3/4 versus 1 versus 0 — tells
the two apart. Failing open on the unknown case would arm a replacement over a live unit.

## Consequences

- `cancel`/`cancelByTask` no longer claim a unit is stopped when the manager did not
  answer. The unit's fate is reported, logged, and — on cleanup paths — does not block the
  deletion.
- The port signature changed: `cancel`/`cancelByTask` return `ReminderCancelOutcome`
  instead of `Unit`. Every implementation (Android, JVM, fakes) and every caller was
  updated.
- A unit armed while notifications were healthy stays stoppable after notifications break.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/ReminderScheduler.kt`
- `shared/src/jvmMain/kotlin/com/singularity/todo/feature/reminders/JvmReminderScheduler.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/reminders/JvmReminderSchedulerCancelTest.kt`
- `docs/decisions/2026-10-07-reminders-capability-gate.md`
