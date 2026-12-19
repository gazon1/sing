---
title: "The Desktop re-arm leaves a running delivery alone"
date: 2026-12-17
tags: [reminders, desktop, systemd]
status: accepted
---

## Context

The Desktop launch-time re-arm (`JvmReminderRearm`) asks the alarm store what is armed
before it arms anything: a timer that is already armed for this reminder and this moment is
left exactly as it is, and only a unit that is missing or armed for another moment is
replaced. The decision that introduced that is
`docs/decisions/2026-12-16-the-desktop-re-arm-keeps-the-timer-that-is-already-armed.md`.

The question it asked was answered by the **timer** alone: `systemctl --user is-active
<unit>.timer`. A unit is a pair — a transient `.timer` and the `.service` it triggers — and
the pair is in different states at exactly the moment that matters.

`systemd` activates the timer, the timer triggers the service, the timer goes **inactive**,
and the service — which *is* the delivery (`fire-reminder <id> <userId> <fireAt>`) — keeps
running while it shows the notification and takes the cross-process reminder lock. The
timer's inactivity is not the absence of a delivery; it is the delivery's own progress.

The re-arm read that as "there is no unit here", stopped the unit, and the stop killed the
delivery that was in flight: the reminder stayed in the database, no notification arrived,
and nothing retried it. The cross-process lock did not save the delivery either — it is
taken by the delivery *after* it starts, so a re-arm that holds the lock first can stop a
delivery that has not reached the lock yet.

The window is wider than it looks. `systemd-run --on-calendar=@<epoch-seconds>` rounds the
moment down to the second, so a timer can fire while the row's `fireAt` is still formally in
the future — the delivery and the re-arm can overlap on a reminder that has not fired yet.

## Idea

1. **Ask about the service before anything is stopped.** The timer says whether an alarm
   waits; the service says whether a delivery runs.
2. **A running delivery is never stopped by a re-arm.** It is left alone and the arm fails
   with a report of the state it found.
3. **An unreadable service state is unknown, not absent.** It stops nothing and creates
   nothing.
4. **Do not wait for the delivery.** The delivery may be waiting for the very lock the
   re-arm holds; waiting for it would deadlock.
5. **Keep the conservative policy inside the re-arm.** An explicit `schedule()` still
   replaces the unit — an edit is a deliberate "this reminder is now at this moment".

## Decision

`JvmReminderScheduler.inspectArmedUnit()` classifies a unit that is not armed for this
reminder only after asking about its service. The states are:

| Service state | Classification | What the re-arm does |
|---|---|---|
| running (`is-active` → 0) | `DeliveryRunning` | nothing is stopped, nothing is created, the arm fails loudly |
| inactive (3) or no such unit (4) | `NotArmed` / `Stale` | the unit may be replaced |
| no answer (1) or a failed query | `Unknown` | nothing is stopped, nothing is created, the arm fails loudly |

The failing arm is the re-arm pass's ordinary per-reminder failure: it is reported in
`Report.failed` and the pass continues with the next reminder. The Android alarm contract
does not change — Android has no separate delivery process, and its alarm is replaced by the
next `setExactAndAllowWhileIdle`.

## Rationale

The alternative policies were considered and rejected:

- **Wait for the running service to finish, then replace.** The delivery takes the
  cross-process reminder lock, and the re-arm holds it while it waits. The delivery waits
  for the lock, the re-arm waits for the delivery: a deadlock on the launch path.
- **Kill the service and re-arm anyway.** That is the defect: the notification is lost and
  never retried, and the row keeps saying the reminder is set.
- **Treat an unreadable service state as "not running".** That is the same defect with a
  different trigger: an unreachable manager would let the re-arm stop a delivery it could
  not see.
- **Stop the timer but not the service.** The timer is not what delivers; leaving the
  service alone while arming a replacement would leave two deliveries for one reminder.

Failing the arm is the honest answer: the re-arm reports what it found, and a reminder
whose delivery is running is a reminder that is being taken care of right now.

## Consequences

- The re-arm no longer removes a delivery that is in flight; a reminder in that state is
  reported as a failed arm instead of being silently re-armed.
- `ensureArmed()` gained a new failure mode, so the re-arm's log carries one more line for
  a reminder that was about to fire — the pass counts it as failed, and the launch
  continues.
- `schedule()` is unchanged: an explicit user change still replaces the unit, including a
  unit whose service is running.
- The classification of a unit as `NotArmed` now costs one more subprocess call
  (`is-active` on the service). It is a bounded call, and it is the call that keeps a
  delivery alive.

## Links

- `docs/decisions/2026-12-16-the-desktop-re-arm-keeps-the-timer-that-is-already-armed.md`
- `docs/architecture/reminders-and-notifications.md`
- `shared/src/jvmMain/kotlin/com/singularity/todo/feature/reminders/JvmReminderScheduler.kt`
- `shared/src/jvmMain/kotlin/com/singularity/todo/feature/reminders/JvmReminderRearm.kt`
