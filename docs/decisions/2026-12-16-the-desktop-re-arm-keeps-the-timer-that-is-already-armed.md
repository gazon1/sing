---
title: "The Desktop re-arm keeps the timer that is already armed"
date: 2026-12-16
tags: [reminders, desktop, systemd]
status: accepted
---

## Context

The Desktop launch-time re-arm (`JvmReminderRearm`) arms every future reminder on every
app launch, because a `systemd --user` transient timer dies with the user manager: reboot,
logout and `systemctl --user daemon-reload` all leave the reminder rows in the database
with no timer behind them.

It armed them the way an edit arms a reminder: stop the same-named unit, then create it
again. The stop is not a detail — `systemd-run` refuses to create a transient unit whose
name is taken, so the old unit has to go before the new one can exist.

That made every launch destructive. The timer that was working a second before the launch
was stopped first, and if the creation then failed — a transient systemd error, a user
manager that had just gone away — the reminder was left in the database with no alarm
behind it. The row says the reminder is set, and it will not arrive. The next launch would
try again, but the reminder was meanwhile unarmed, and the user had no way to see that.

The name of the unit cannot answer the question that would fix this. The unit is named
`singularity-reminder-<user>-<id>`, and it is **reused** when the reminder is re-timed —
the id is the same, so the name is the same — while the moment the timer is armed for is
not.

## Idea

1. **Ask the alarm store what is armed, before touching anything.** A timer that is armed
   for this reminder and this moment is left exactly as it is.
2. **Read the unit's own command line to answer the question.** The service the timer
   triggers runs `fire-reminder <reminderId> <userId> <fireAt>`, and that argv says whose
   reminder the unit is and which moment it was armed for. A unit whose command line does
   not name this reminder and this moment is a unit for something else.
3. **Keep an unknown state unknown.** A user manager that does not answer leaves the timer
   alone and fails the arm; unknown is not absent.
4. **Keep the replacement arming where it belongs.** The ordinary `schedule()` still
   replaces: an edit means "this reminder is now at this moment".

## Decision

The re-arm asks before it arms. `JvmReminderScheduler` gained a narrow JVM-local contract,
`JvmReminderArming.ensureArmed(reminder)`, which:

- reads `systemctl --user is-active <unit>.timer` — active (0), inactive (3) and "no such
  unit" (4) are the three answers that mean something, and anything else is unknown;
- for an active timer, reads `systemctl --user show <unit>.service --property=ExecStart
  --value` and compares the `fire-reminder <id> <userId> <fireAt>` arguments with the row;
- **leaves the unit alone** when they match (`AlreadyArmed`), **replaces** it when the unit
  is armed for another moment or another reminder, **creates** it when there is none, and
  **fails without touching anything** when the state could not be established.

The re-arm pass calls that instead of `schedule()`, and the report distinguishes the two
outcomes: a launch that found everything already armed is not a launch that armed nothing.

The Android alarm contract does not change. Android replaces the alarm for a reminder id
with its next `setExactAndAllowWhileIdle`, so it has no equivalent question to ask, and the
port `ReminderScheduler` keeps its shape — the new contract is JVM-local and sits beside
it.

## Rationale

The timer whose loss is irrecoverable is the one that matches the row: it is the only one
that can deliver anything. A timer armed for another moment cannot — the delivery compares
the moment the timer fired for with the moment the row names, and drops the fire as
superseded — so replacing it destroys nothing that could have arrived.

Reading the command line rather than trusting the name is what makes the check honest: the
name is reused on purpose when the moment changes, so a name that matches proves only that
the unit belongs to the reminder, never that it is armed for the moment the row has now.

The unknown case keeps the fail-closed behaviour of the rest of the scheduler. A manager
that does not answer is not a unit that is not there, and treating it as one would turn a
manager outage into a destroyed timer on every launch.

## Consequences

- The launch-time re-arm no longer touches a timer that is already armed for the row's
  moment, so a transient systemd failure cannot take a working reminder away.
- A reminder whose unit is armed for another moment is still replaced, and the replacement
  is still not atomic: the old unit is stopped before the new one is created. The re-arm
  has no compensation for that, because a stale timer cannot deliver anything — but the
  failure is reported per reminder and the next launch tries again.
- The re-arm costs one `is-active` probe and, for an armed timer, one `show` per reminder
  on every launch.
- `Subprocess` gained `captureOutput`: a command whose **answer** matters, with the exit
  code and the output together. Nothing else in the repository reads a subprocess's
  output yet.

## Links

- `shared/src/jvmMain/kotlin/com/singularity/todo/feature/reminders/JvmReminderArming.kt`
- `shared/src/jvmMain/kotlin/com/singularity/todo/feature/reminders/JvmReminderScheduler.kt`
- `shared/src/jvmMain/kotlin/com/singularity/todo/feature/reminders/JvmReminderRearm.kt`
- `docs/architecture/reminders-and-notifications.md`
