---
title: "A delivery checks the moment its alarm was armed for"
date: 2026-12-15
tags: [reminders, notifications, concurrency]
status: accepted
---

## Context

A reminder is addressed by id. The row is `reminder -> fireAt`, the alarm is
`(profile, reminder) -> fireAt`, and the delivery is handed the **id** — the id does not
change when the user moves the reminder.

So a delivery cannot tell *which* moment woke it. The row says the new time, the alarm
that fired was armed for the old one, and the delivery — reading the row by id — would
show the reminder for a moment the user has moved away from, and then retire the new row
as if it had been shown. The check that was supposed to prevent this lived in the retire
step, which runs *after* the notification is already on the screen.

The reminder lock does not close this. It is process-local, and the Desktop one-shot fire
runs in a `fire-reminder` unit in another process. Even inside one process, the lock was
taken after the row had been read and after the notification had been posted.

## Idea

1. **Check the row at retire time only.** Keep the post first and compare the row before
   deleting it.
2. **The delivery carries the moment.** Pass the fire moment the alarm was armed for into
   the delivery, and compare the row against *that*.
3. **Pass the whole row.** Deliver the snapshot the fire was enumerated from and trust it.

Option 1 is what was wrong: by the time it runs, the notification may already be visible,
which is the part the user cannot unsee. Option 3 trusts a snapshot that may be stale by
definition — it was read when the fire was enumerated, and the catch-up enumerates rows
that may have been moved since.

## Decision

**The fire moment travels with the alarm.**

- Android: `AlarmManagerReminderScheduler` puts it in the `PendingIntent`
  (`EXTRA_REMINDER_FIRE_AT`), and `AlarmReceiver`/`AlarmHandler` hand it to the delivery.
- Desktop: the systemd unit's argv carries it (`fire-reminder <id> <user> <fireAt>`), and
  `JvmReminderFireCommand`/`JvmReminderFireRunner` hand it to the delivery.
- Catch-up: the enumerated snapshot's own `fireAt` is the expectation.

**The delivery is one critical section.** Under the reminder lock it re-reads the row
(owner-scoped, by the id *and* the profile the alarm was armed for), compares its
`fireAt` with the expected moment, shows the notification, and retires a one-shot row — all
before the lock is released. Nothing can move the reminder between the check and the post.

**A row that no longer names that moment is not shown and not retired.** The outcome is
`Outcome.Superseded`: nothing failed, nothing is owed, and there is nothing to retry. It
is not an error and not a missing notifier.

**A fire with no expectation is delivered as the row is.** An alarm armed by an older
build carries no moment; there is nothing to compare, so the row is shown as it is. A
*malformed* Desktop moment is a different thing: the invocation is refused rather than
guessed at.

## Rationale

**Why the moment travels with the alarm.** The alarm is the only thing that knows which
moment it was armed for. The row is mutable and the id is not, so the row cannot answer
the question by itself. Carrying the moment makes the fire self-describing: the alarm
knows what it is for, and the row is only consulted to find out whether that is still
what the user wants.

**Why the row is read under the lock, by owner.** The alarm key is `(profile, reminder)`,
so the delivery has to charge the fire to the profile the alarm was armed for — not to
whatever profile happens to be active when the fire arrives. The owner-scoped read is what
makes that true, and it is also what makes a Desktop fire for a non-active profile work.

**Why `Superseded` is not an error.** The notification was not owed: the alarm that woke
the delivery was already replaced when the user moved the reminder, and the new alarm
fires at the new moment. Treating it as a failure would produce a retry for a moment the
user has moved away from — a second notification for a time they chose not to keep.

**Why the retire step still compares the row.** The lock is process-local. The one-shot
fire in the Desktop `fire-reminder` process does not share it, so the row is the only
thing both processes can agree on, and the retirement still checks the row's fire moment
and offset before deleting it.

## Consequences

- A reminder the user moved is not shown at the old moment, and the new row is not
  retired by the old alarm.
- The alarm payload changed, so an alarm armed by an older build still fires — without an
  expectation, and therefore without the staleness check. That is the price of the
  compatibility path, and it is one build old.
- The delivery's outcome set grew by one: `Superseded` means the alarm was for a moment
  the reminder no longer names.
- The catch-up fires what it enumerated: a row moved since the enumeration is `Superseded`
rather than shown at the old moment.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/ReminderDelivery.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/alarms/AlarmContract.kt`
- `shared/src/androidMain/kotlin/com/singularity/todo/feature/reminders/AlarmManagerReminderScheduler.kt`
- `shared/src/androidMain/kotlin/com/singularity/todo/feature/alarms/AlarmReceiver.kt`
- `shared/src/jvmMain/kotlin/com/singularity/todo/feature/reminders/JvmReminderFireCommand.kt`
- `shared/src/jvmMain/kotlin/com/singularity/todo/feature/reminders/JvmReminderFireRunner.kt`
- `docs/architecture/reminders-and-notifications.md`
