---
title: "The Desktop reminder lock is a file"
date: 2026-12-15
tags: [reminders, desktop, concurrency]
status: accepted
---

## Context

The Desktop delivers a one-shot reminder in the `fire-reminder` process that systemd runs for
it. That process is a second JVM: it has its own Koin graph, its own
`ReminderMutationCoordinator`, and therefore its own `Mutex`.

The one lock that every reminder mutation takes
(`docs/decisions/2026-12-15-one-lock-for-every-reminder-mutation.md`) is therefore not one
lock on the Desktop — it is two mutexes that do not overlap, and two mutexes do not
serialize anything. The delivery could read the row, let the app move the reminder, and
then show the notification for the moment the reminder no longer names:

1. the delivery process reads the row and sees the fire moment the alarm was armed for;
2. the app process moves the reminder and writes the new fire moment;
3. the delivery process posts the notification — for the old moment, after the user moved
   it — and then re-reads the row, finds it changed, and does not delete it.

Step 3's re-read protects the *data*. It cannot take the notification back: it is already
on the user's screen. The re-read is the second line of defence, not the guarantee, and the
old ADR's claim that the row comparison is what makes another process safe was wrong about
the one thing that matters — what the user sees.

## Idea

1. **A claim in the database.** The delivery atomically claims the row for the fire moment
   it was armed for, and a move may only write a fire moment nobody has claimed.
2. **A lock file.** Both processes lock the same file, and the operating system arbitrates
   it.
3. **Leave it as it is.** The row comparison is enough; the notification that slipped
   through is a rare edge.

Option 1 is a schema change, a migration, and a recovery story for a delivery that claimed
a row and died before publishing — a much larger surface than the defect needs. Option 3 is
the defect itself.

## Decision

**The reminder coordinator takes a cross-process lock, and on the Desktop that lock is a
file.** `CrossProcessReminderLock` is a port with two implementations:

- `ProcessLocalReminderLock` — Android. The app owns the reminders and fires them
  itself, so the in-process mutex is the whole guarantee and this lock does nothing.
- `JvmCrossProcessReminderLock` — the Desktop. One file, one kernel lock, held for the
  whole critical section.

**The lock covers the check and the show.** The delivery's critical section is the read, the
comparison and the notification: a check that is not held together with the show is a
check with a gap in it, and the gap is where the race lives. Every other owner takes the
same lock for the whole of its change, because every owner goes through the coordinator —
there is one place that takes the lock, so there is no path that can forget it.

**An owner that acts on a snapshot reads the row again.** The launch-time re-arm starts
from a snapshot of the reminder rows: it says which reminders exist, not the moment they
fire now. A reminder that is moved while the pass runs would otherwise be armed for the
moment in the snapshot, and the arm would replace the timer of the moved reminder — the
row would say one moment, the timer another, and the delivery would drop the notification
as superseded. The re-arm therefore reads the row again and arms the row it read, both
inside one coordinator block. The scheduler cannot do this itself: it does not own the
row, so it cannot tell which version of it the caller meant to restore.

**One key, and it is stable.** The lock file is named by the app's data directory, which
both processes resolve the same way. It does not depend on the profile, the reminder or the
moment, and one file for the whole reminder subsystem is deliberate: a key that every owner
has to compute is a key that some owner can compute differently, and a missed key is a
missed lock.

**The lock is released when the holder dies.** The kernel holds the lock on behalf of the
open file description, so a process that is killed — `SIGKILL`, a crash, a power loss — releases
it exactly as a process that returns normally does. There is no stale lock to break,
because the lock is not a fact recorded in the file: the file only names it.

**The in-JVM serialization is a coroutine mutex, not a thread lock.** The kernel's lock
belongs to the open file description, so a second attempt to lock the same file from the
same JVM fails with an overlapping-lock error rather than waiting; the coroutines of one
JVM are therefore serialized first, per lock-file path. That serialization must not be
owned by a thread: the critical section suspends — the notification is published, the
database is written — and a suspended coroutine resumes on whatever thread the dispatcher
hands it. A thread-owned lock released from that thread throws, and the thread that took
it stays the owner forever, which would block every later reminder on the host. The
coroutine mutex has no thread affinity.

**The database stays as it is.** No schema change, no migration, no claim column and no
recovery path for a claimed row.

## Rationale

**Why a file and not a claim.** The defect is a missing mutual exclusion between two
processes over one row. A file lock is exactly that, and it comes with crash safety for
free. A claim in the database would also work, but it trades a lock for a state machine:
who releases a claim whose process died, and what the move is allowed to do while a claim
is outstanding. That is a schema, a migration and a recovery policy — a much larger change
than the defect justifies.

**Why the delivery needs it and the row comparison does not suffice.** The row comparison
decides whether the row that fired is still the row that is stored. It cannot unshow a
notification. The lock is what makes the notification itself correct.

**Why the lock is in the coordinator and not in each owner.** A lock that every owner has
to remember to take is a lock some owner will not take. The coordinator already is the one
place every reminder change goes through, so the cross-process lock is taken there and
the protocol cannot be forgotten by a path that forgot it.

**Why Android is not touched.** Android has one process that owns the reminders. A file
lock there would be a second mechanism for a problem Android does not have, and it would
make the Android delivery depend on a filesystem.

## Consequences

- The Desktop delivery cannot show a notification for a moment the reminder no longer
  names: the move waits for the delivery's critical section, and the delivery's critical
  section covers the notification.
- The row comparison before the retirement stays: it protects the *row* against a change
  made by something that does not take the lock at all, and it is what decides whether a
  one-shot is retired.
- The reminder subsystem now has one lock file in the app's data directory. It is created
  on demand and never has to be cleaned up.
- The critical section is held while the notification is posted, so a slow
  `notify-send` delays the next reminder change by that much. The notification is
  milliseconds; the alternative is a wrong notification.
- A new platform with more than one process has to provide a `CrossProcessReminderLock`.
  The port exists for that, and the inert implementation is the honest answer for a host
  with one process.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/CrossProcessReminderLock.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/ReminderMutationCoordinator.kt`
- `shared/src/jvmMain/kotlin/com/singularity/todo/feature/reminders/JvmCrossProcessReminderLock.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/ReminderDelivery.kt`
- `docs/decisions/2026-12-15-one-lock-for-every-reminder-mutation.md`
- `docs/architecture/reminders-and-notifications.md`
