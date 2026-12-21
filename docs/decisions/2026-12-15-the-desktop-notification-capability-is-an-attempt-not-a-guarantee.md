---
title: "The Desktop notification capability is an attempt, not a guarantee"
date: 2026-12-15
tags: [reminders, desktop, notifications]
status: accepted
---

## Context

`JvmNotifier.probeNotifySend()` ran `notify-send --version` and returned its exit code.
That proves a **binary** is on the host. It proves nothing about whether a notification
daemon is listening, whether a session bus exists, or whether a graphical session is
reachable — all of which `notify-send` needs to actually put a notification on screen.

`JvmReminderScheduler.isSupported` was then
`userSystemdAvailable() && notifier.isSupported`, so the conjunction of two halves was
reported as one. The failure mode that follows:

1. `isSupported == true` on a host with `notify-send` but no session bus;
2. the user saves a reminder;
3. systemd creates the timer successfully;
4. the timer fires, `notify-send` runs, delivers nothing, and exits non-zero;
5. every exit code in the chain says the reminder fired, and the row is retired.

The last step is the part that loses data: the reminder row was retired on the strength of
a delivery nobody checked, so the user has neither a notification nor a reminder.

## Idea

1. **Probe the delivery path for real.** Ask the bus whether a notification daemon
   answers (`gdbus`, `busctl`), or fire a trial notification and see whether it
   appears.
2. **Report the capability honestly and let the attempt be the proof.** Say a notification
   *can be attempted*, measure only what can be measured without side effects, and make
   the attempt observable so a failure is a failure rather than a silent success.

Option 1 alone is not available: `gdbus`/`busctl` is a dependency this repository does not
have and is not going to grow for a capability probe, and a trial notification is a visible
notification on the user's screen as the price of asking whether notifications work. Option 1
also cannot be complete — a daemon can answer the bus and still fail to render.

## Decision

**1. `isSupported` means "can attempt", not "will deliver".** `Notifier.isSupported` is
re-read as a *capability to attempt a delivery*. What it measures, and what it cannot:

| Fact | Measured by | Can it be false later? |
|---|---|---|
| `notify-send` exists and runs | `notify-send --version` exits 0 | no |
| a session bus is advertised | the bus socket exists on the filesystem | yes |
| a notification daemon answers that bus | **not measured** | yes |

**2. The session bus is the second half of the probe.** `notify-send` without a bus runs
and delivers nothing. The bus socket is a file, so asking whether it is there costs one
`exists()` and no dependency — this is why the probe is a file check and not a bus call.
An address whose transport cannot be inspected (an abstract socket) counts as **present**:
unverifiable is not absent, and failing closed there would disable reminders on a host whose
bus works. With no address and no runtime directory there is no bus at all, and the host is
not capable.

**3. The attempt is the proof, and it is reported.** `JvmNotifier.post()` raises on a
non-zero `notify-send` exit rather than returning normally. A failed delivery therefore
**keeps the one-shot reminder row** — the row the user still owns is what stops a lost
reminder from becoming silent data loss. The Desktop launcher exits non-zero on a failed
delivery, so systemd is told the truth as well.

**4. The scheduling capability is a different question.** Whether a *timer* can be armed is
answered by `ReminderScheduler.isSupported`, and the two facts are read separately: a
host can arm a timer and display nothing, and a host can display notifications and
schedule nothing. Collapsing the two into one flag hides which half is missing.

## Rationale

**Why not probe the bus.** The constraint is explicit: no new dependency for a D-Bus check.
`gdbus`/`busctl` is not a library this project takes, and a trial notification is a visible
side effect on the user's screen at a moment the user did not ask for. A file check on the
bus socket answers the question that can be answered without side effects, and the answer
it cannot give is documented rather than hidden.

**Why the binary check is not enough.** `notify-send --version` talks to nothing. It is a
statement about the filesystem, not about the session. Treating it as a delivery guarantee is
the defect.

**Why the row is kept on a failed delivery.** The row is the half of the reminder the user
owns. A delivery that failed is not a reminder that was handled; retiring the row would
turn "the notification did not appear" into "the reminder does not exist", and the second
is invisible.

## Consequences

- The Desktop capability gate now means "a notification can be attempted here". The KDoc on
  `Notifier.isSupported` says so, and the delivery limit is stated where it is read.
- A headless host with `notify-send` installed but no session bus no longer advertises a
  reminder capability it cannot honour.
- A failed `notify-send` keeps the reminder row and surfaces a failed delivery; it no
  longer retires the row on the strength of an exit code nobody checked.
- The scheduler reads its two capabilities separately, so a unit armed while notifications
  worked stays stoppable after notifications break (see
  `2026-12-15-a-desktop-cancellation-reports-what-it-confirmed.md`).

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/notifications/Notifier.kt`
- `shared/src/jvmMain/kotlin/com/singularity/todo/core/notifications/JvmNotifier.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/notifications/JvmNotifierTest.kt`
- `docs/decisions/2026-10-07-reminders-capability-gate.md`
