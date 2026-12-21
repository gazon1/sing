# Reminders and notifications

> **Reference, not a procedure.** This describes the current state of reminders and notifications. It goes
> stale whenever the code changes, so a change to it updates this file in the same commit.
> A document that has to be re-read after every refactor is in the wrong place —
> procedures belong in `.agents/skills/`.
>
> Moved out of the skill `singularity-todo-notifications` on 2026-10-15; the reason is recorded in
> `docs/decisions/2026-10-15-reference-skills-become-documents.md`.
>
> **The contract itself lives in `specs/018-reminders-architecture/spec.md`.** That specification is
> the source of truth for what a reminder is, who serializes its changes, and what the two
> platforms guarantee. This document describes the current shape of the code around it; where the
> two disagree, the specification wins.

## Current Architecture

```
ReminderScheduler (interface — commonMain)
    │
    ├── AlarmManagerReminderScheduler (androidMain)
    │       └── AlarmManager.setAlarmClock — exact, survives Doze/reboot/process death
    │
    └── JvmReminderScheduler (jvmMain)
            └── systemd --user transient timer → launches packaged app
                (`fire-reminder <id> <userId>`) which reads fresh task
                title from Room and posts via JvmNotifier (notify-send)

AlarmReceiver (androidMain) — multi-action BroadcastReceiver
    ├── ACTION_REMINDER_FIRE        → read DB, post notification (stale-text fix)
    ├── ACTION_POMODORO_PHASE_END  → post "Work ended / Back to work"
    ├── ACTION_BOOT_COMPLETED      → catch-up (≤20) + reschedule all
    └── ACTION_REMINDER_DATA_CHANGED → reschedule all
```

## Supported contract (product)

- **Android:** reminders are scheduled and delivered. `AlarmManagerReminderScheduler`
  uses `setAlarmClock` for exact, Doze-resistant timing. `setAlarmClock` is **not** exempt
  from exact-alarm access: on API 31+ it throws `SecurityException` without
  `USE_EXACT_ALARM` or `SCHEDULE_EXACT_ALARM`, both of which the manifest declares (see
  `docs/decisions/2026-09-29-pomodoro-exact-alarm-crash.md`). `AlarmReceiver` posts the
  notification and catches up on `BOOT_COMPLETED`.
- **JVM Desktop (Linux, systemd user session + `notify-send`):** reminders are
  scheduled and delivered. `JvmReminderScheduler` arms one `systemd --user`
  transient timer per reminder; the timer runs the packaged app launcher with
  `fire-reminder <reminderId> <userId>`, which resolves the active profile,
  reads the fresh task title from Room, posts through `JvmNotifier`, and retires
  one-shot reminders. Desktop re-arms future reminders on app launch
  (`JvmReminderRearm`) because transient timers do not survive user-manager
  restart/logout/reboot.
- **JVM Desktop without systemd user session or without `notify-send`:**
  `ReminderScheduler.isSupported` is `false` (and the scheduler throws on
  `schedule()`). Task-reminder UI refuses to persist/schedule and shows an error;
  no reminder row is stored as "armed". This covers headless/CI/SSH sessions and
  desktops that do not provide the required host capabilities.
- **Project reminders:** not deliverable on any platform yet
  (`PROJECT_REMINDERS_SUPPORTED = false`); the UI is gated off.

The UI must check `ReminderScheduler.isSupported` (and notification permission via
`Notifier.isSupported`) before persisting a reminder row. A stored row is a user-visible
claim that the reminder exists.

## Why AlarmManager (not WorkManager)?

| Критерий | WorkManager | AlarmManager |
|---|---|---|
| Exact timing in Doze | ❌ (approximate only) | ✅ (`setAlarmClock`) |
| Survives process death | ✅ | ✅ |
| Survives reboot | ✅ | ✅ (BOOT_COMPLETED) |
| Permission for exact alarms | `SCHEDULE_EXACT_ALARM` | `USE_EXACT_ALARM` or `SCHEDULE_EXACT_ALARM` (API 31+); `setAlarmClock` is **not** exempt |
| Extra dependency | Heavy | None (built-in) |
| Multi-action receiver | N/A | ✅ (Orgzly pattern) |

## There is no NotificationPort — it was deleted

There used to be a notification port in `commonMain` with a JVM
implementation over `notify-send`/`at` and an Android stub. It was **removed on
2026-10-07** (`46d4da37`, "a port nothing injected was deleting every at job on the
host"): nothing ever injected it, so on the JVM every notification resolved to the
no-op branch and the reminder simply never fired. A port that is never injected is
worse than no port, because it reads as working.

Scheduling now goes through `ReminderScheduler` (per-platform) and delivery through
`AndroidNotifier` on Android. **Do not reintroduce a scheduling port** unless it is
wired in the same commit — that is precisely what the deleted port got wrong.

## ReminderScheduler Interface

```kotlin
interface ReminderScheduler {
    val isSupported: Boolean

    suspend fun schedule(reminder: Reminder)
    suspend fun cancel(id: ReminderId, userId: UserId): ReminderCancelOutcome
    suspend fun cancelByTask(taskId: TaskId, userId: UserId): ReminderCancelOutcome
}

sealed interface ReminderCancelOutcome {
    data object Cancelled : ReminderCancelOutcome
    data class Unconfirmed(val reason: String) : ReminderCancelOutcome
}
```

`isSupported` is the capability gate: callers check it before persisting a reminder row.
`schedule()` must throw `RemindersUnsupportedException` on an unsupported platform (never
silently no-op), and it throws `ReminderNotArmedException` when a specific supported arm is
refused — today, when the reminder's fire time is already past at arm time (a raced arm the
slot's early pre-write check could not catch). A past-due arm is never a silent success: the
slot catches the refusal and rolls the row back, deleting a new reminder or restoring and
re-arming the previous one. `cancel()`/`cancelByTask()` differ per platform: on Android they
are local calls into `AlarmManager` and always report a confirmed cancellation, while on
Desktop a user manager that cannot be reached is an **unknown** state and never a confirmed
cancellation — the scheduler sends no command and reports `Unconfirmed` (FR-014), because the
unit it armed earlier may still be armed.

On a supported platform they **report** what they achieved. `ReminderCancelOutcome.Cancelled`
means the alarm is confirmed gone — it was stopped, or there was nothing to stop (a missing
unit is an idempotent success). `ReminderCancelOutcome.Unconfirmed(reason)` means the
platform could not confirm it: the stop was refused and the unit is still active, or the
systemd user manager did not answer. A cancellation never throws: it runs on cleanup paths
(deleting a task, dropping a due date), and a cleanup that always fails makes the operation
it cleans up after impossible. Callers decide what an unconfirmed cancellation means:
cleanup paths proceed (deleting the reminder row is safe — a stale alarm that fires later
finds no row and shows nothing), while a re-arm refuses to arm a second timer over a
possibly-live first one. See
`docs/decisions/2026-12-15-a-desktop-cancellation-reports-what-it-confirmed.md`.

## A refusal names its cause

The reminder sheet refuses to store a reminder the platform cannot deliver, and the
refusal the user reads has to name a cause they can act on. The scheduler's capability is
the **conjunction** of two halves — it can arm a timer, and a notification can appear — so
the missing half is identified first: a host whose systemd user manager does not answer is
told that reminders are not available on this desktop, a host whose notifications are off is
told that a reminder needs notifications to be on. Checking the halves in the other order
would tell the second user that their desktop cannot schedule reminders, which is true and
useless.

The same rule applies to a refusal that arrives **after** the capability gate let the write
through: a Desktop whose user manager goes away between the gate and the arm refuses the
alarm for exactly that reason, and the message names it instead of the generic "failed to
set reminder". A failure the platform cannot name keeps the generic message — an unknown
cause is not dressed up as an environment limitation the user cannot check.

## AlarmManagerReminderScheduler

Uses `AlarmManager.setAlarmClock` for exact, Doze-resistant timing. It is **not** exempt
from exact-alarm access: on API 31+ `setAlarmClock` throws `SecurityException` without
`USE_EXACT_ALARM` or `SCHEDULE_EXACT_ALARM`. The manifest declares both — `USE_EXACT_ALARM`
is the grant-on-install permission for alarm/timer apps, and `SCHEDULE_EXACT_ALARM` is the
user-revocable special access declared alongside it. See
`docs/decisions/2026-09-29-pomodoro-exact-alarm-crash.md`.

Key format: `"reminder:${userId.value}:${id.value}"` (cross-profile isolation).

**Stale-text fix:** title/body are NOT passed via PendingIntent extras.
`AlarmReceiver.handleReminderFire()` reads the fresh task title from Room DB at fire time.

**Past-due arm is an explicit refusal, not a silent return.** If `fireAt <= now` when
`schedule()` runs, the scheduler throws `ReminderNotArmedException` instead of returning
normally. This changes only error signaling: Android still never fires a past or present
alarm immediately, and every future reminder goes through the same `setAlarmClock` call with
the same PendingIntent, key, Doze and boot behavior. The slot's `catch (Exception)` runs the
existing compensation (delete a new row and cancel, or restore the previous row and re-arm
it). The non-slot callers are safe: the boot/data-changed re-arm in `AlarmHandler.catchUp`
already filters to future rows (`fireAt > now`) and narrow-catches a raced
`ReminderNotArmedException` per item so one imminent reminder cannot abort the whole batch,
while `ReminderCatchUpWorker` (retry) and `AlarmReceiver`'s `CoroutineExceptionHandler`
(report) remain the outer net; the Google Tasks sync move wraps `schedule()` in
`runCatchingResult`, logs a failure without abandoning the import, and refuses to write
the new time when the arm was refused (see the move ordering below).

## Calendar sync moves a reminder

`GoogleTaskApplier.moveReminders()` moves a reminder when the task's due time changes. A
move is three acts — cancel the old alarm, arm the replacement, write the row — and the
**order** is the contract: the row is written last, once the alarm exists.

- An **unconfirmed** cancellation (`ReminderCancelOutcome.Unconfirmed`) aborts the move.
  The platform did not confirm that the old alarm is gone, so arming a replacement would
  leave two alarms for one reminder — and the old one could fire for a row that says the
  new time. The row keeps the time it had.
- A **refused** replacement arm (a raced past-due refusal raises
  `ReminderNotArmedException`) leaves the row untouched and puts the previous alarm back.
- A **failed** row write drops the new alarm and puts the previous one back.

Only a complete move — row *and* alarm — is counted in `remindersMoved`. A move that lands
in the past is not a move: both schedulers refuse a past-due arm, so the reminder stays at
its old time, and the next re-arm decides what happens to a moment that has passed. See
`docs/decisions/2026-12-15-a-reminder-move-writes-the-row-last.md`.

## One lock for every reminder mutation

`ReminderMutationCoordinator` is the single lock every change to a reminder takes — the
task detail screen, the calendar sync, the task deletion path, the delivery and the Desktop
launch-time re-arm. A reminder is two halves (the row and the alarm) and the halves only
mean something while they agree, so the unit of serialization is *one reminder, changed by
one owner, from one snapshot of the row*.

- **Lock order: coordinator → scheduler.** The scheduler's own mutex (the one that
  serializes the `systemctl` calls) is always the inner one. No path takes them the
  other way round — a scheduler call that reached back for the coordinator would deadlock
  against a caller that holds the coordinator and waits for the scheduler.
- **The lock is not reentrant.** An owner that needs two steps takes it once and does both
  inside it.
- **The lock crosses a process boundary where it has to.** The Desktop `fire-reminder` unit
  runs in another process, and a `Mutex` does not reach it. So the coordinator takes a
  second lock, a **cross-process** one, for the same critical section: on Android it is
  inert (one process owns the reminders), on the Desktop it is a lock file the operating
  system arbitrates. See `docs/decisions/2026-12-15-the-desktop-reminder-lock-is-a-file.md`.

The calendar sync takes the lock around the *task write and the reminder move together*,
not around the reminder move alone: the task write is what makes the new due moment
known, and a reminder the user wrote after that point already accounts for the new moment.
Moving such a row by the same delta would land it a delta too far. The lock is held for
one task's change and not for the whole import — the rest of the pass does not touch
reminders.

See `docs/decisions/2026-12-15-one-lock-for-every-reminder-mutation.md`.

## The Desktop lock crosses the process boundary

The Desktop delivers a one-shot reminder in the `fire-reminder` process that systemd runs —
a second JVM with its own mutex. Two mutexes do not serialize anything, so the delivery
could read the row, let the app move the reminder, and show the notification for the old
moment. Re-reading the row before the retirement does not help: the notification is
already on the screen by then.

So `ReminderMutationCoordinator` takes a `CrossProcessReminderLock` as well, and holds it
for the same critical section — the check **and** the show for the delivery, the whole
change for every other owner. Every owner goes through the coordinator, so there is one
place that takes the lock and no path that can forget it.

- **Android:** `ProcessLocalReminderLock` — the app owns the reminders and fires them
  itself, so the in-process mutex is the whole guarantee and the lock does nothing.
- **Desktop:** `JvmCrossProcessReminderLock` — one file in the app's data directory
  (`~/.singularity-todo/reminder.lock`), locked with the kernel's advisory lock. The path
  does not depend on the profile, the reminder or the moment, so both processes lock the
  same file.
- **A holder that dies releases the lock.** The kernel holds it on behalf of the open file
  description, so a killed process releases it exactly as a process that returns normally
  does. There is no stale lock to break: the file only *names* the lock.
- **The lock order is coordinator → cross-process lock.** No path takes them the other way
  round.

See `docs/decisions/2026-12-15-the-desktop-reminder-lock-is-a-file.md`.

## The delivery is one critical section, and it knows which moment it was armed for

The delivery reads the row, shows it and retires a one-shot row — all under the reminder
lock, so nobody can move the reminder between the check and the post.

The check is against **the fire moment the alarm was armed for**, not against whatever the
row says now. The alarm is the only thing that knows which moment it was armed for (the
row is mutable and the id is not), so the moment travels with the alarm: in the
`PendingIntent` on Android (`EXTRA_REMINDER_FIRE_AT`), in the unit's argv on Desktop
(`fire-reminder <id> <user> <fireAt>`), and in the enumerated snapshot in the catch-up.

The row is read **owner-scoped** — by the id *and* the profile the alarm was armed for —
because the alarm key is `(profile, reminder)`: a fire is charged to the profile it was armed
for, not to whatever profile happens to be active when it arrives.

- The row is gone, or its `fireAt` is not the moment the alarm was armed for → nothing is
  shown and nothing is deleted. The outcome is `Outcome.Superseded`: the alarm was for a
  moment the reminder no longer names, so no notification was owed and there is nothing to
  retry.
- The row still names that moment → the notification is shown, and a one-shot row is
  retired — but only if it still says what the fired reminder said (the same fire moment
  and the same offset). The lock is what keeps the row from changing between the check
  and the show; the comparison is the second line of defence, and it protects the *row* —
  it also covers a change made by something that does not take the lock at all.
- A failed post does not delete the row: the reminder was not shown, and the row is the
  only record that it is still owed.
- A failed **delete** is logged and does not change the outcome: the notification was
  shown, which is what the user was promised, and a row that stays behind is a reminder
  that fires again. The repository answers with a `Result` of its own, so the failure
  arrives either as an exception or as a failed `Result` — both are logged, and neither
  is swallowed silently.
- A fire with no expectation (an alarm armed by an older build) is delivered as the row
  is; a malformed Desktop moment is refused rather than guessed at.

See `docs/decisions/2026-12-15-a-delivery-checks-the-moment-its-alarm-was-armed-for.md`.

## The task is read inside the lock, and from the repository

The reminder slot counts back from the task's due moment, and it reads the task **inside
the reminder lock, from the repository**. The screen's task flow is a snapshot of a load
that happened when the screen opened; a calendar sync can move the task while the slot
waits for the lock, and a reminder counted back from the stale snapshot would be a
reminder the user never chose. The lock serializes the owners — it does not refresh a
value read before it was taken. A task that is gone gets no reminder at all.

See `docs/decisions/2026-12-15-the-reminder-is-computed-from-the-task-under-the-lock.md`.

## A task leaves the lists with its reminder rows

`TaskRepository.softDelete` writes `archivedAt` on the **task** row and touches nothing in
the reminder store, so deleting a task does not delete its reminders by itself. The
deletion path — and the archiving path, which is the same step for the same reason —
therefore removes the reminders explicitly, under the reminder lock: stop the alarms,
delete the rows, and only then soft-delete the task.

- **The cleanup and the write are one critical section.** The reminder lock is held from
  the cleanup until the task row is archived, so no other owner — the reminder sheet, a
  calendar sync — can write a reminder for the task in the gap between them. A reminder
  written in that gap would belong to a task that has left the active lists, and its alarm
  would still fire for it.
- An **unconfirmed** cancellation does not keep the rows: the row is what makes a leftover
  alarm harmless — an alarm that fires afterwards finds no row and shows nothing.
- A cancellation that **failed outright** is the same case, and says even less: the
  platform's call did not come back with an answer at all. It is treated as an unconfirmed
  cancellation — the cause is logged — and the task goes with its reminders. Blocking there
  would leave the task in the active lists **without** its reminders: a reminder the user
  asked to remove, gone anyway, and a task that cannot be deleted while the platform is
  unreachable.
- A **failed** row deletion keeps the task: the task stays where the user can see it and
  try again, and the error is reported. A task that is gone while its reminder row is
  still there is a reminder the user can neither see nor remove.
- **A series is the same step once more.** `TaskWriter.archiveSeries()` archives the
  members through the task dao, and the task dao knows nothing about reminders. So the
  reminders of every member are removed before the archive — one critical section for the
  whole batch, under the same reminder lock — and a cleanup that fails keeps the series
  where the user can try again.
- **The agenda deletes the same way.** The agenda's single delete and its bulk delete
  remove the reminders of the tasks they delete under the same reminder lock, before the
  task rows are written: a task that leaves the active lists from the agenda leaves its
  reminder rows behind it just as surely as one deleted from its own screen.
- **The undo restores the tasks, not the reminders.** The reminders were removed on
  purpose; a restore that silently re-armed them would deliver notifications for
  occurrences the user has already been reminded about. A restored task is a task without
  a reminder until the user sets one again.

See `docs/decisions/2026-12-15-a-task-leaves-the-lists-with-its-reminder-rows.md`.

## A cancelled move is repaired before the cancellation propagates

The move above compensates for ordinary failures. A **cancellation** is not an ordinary
failure: `runCatchingResult` deliberately lets `CancellationException` through, and the
coroutine that would have run the compensation is gone. So the repair is made explicitly,
in a context that cannot be cancelled, and the cancellation is rethrown afterwards.

The repair reads the row again, because a cancelled write is not a write that did not
happen — the row may have committed before the cancellation reached the caller. The row
decides which alarm has to exist:

- the **new** row is there → the alarm for the new moment is armed;
- the **old** row is there → the alarm that may be armed (the new one) is stopped first,
  and only a *confirmed* stop allows the old one to be armed;
- **no** row → nobody's reminder any more, so no alarm may deliver it.

A repair that fails is attached to the cancellation as a **suppressed** error. The
cancellation stays the reason the import stopped; the failed repair is a fact about the
repair. A cancellation is never turned into an ordinary import failure, and the cancelled
coroutine never continues.

See `docs/decisions/2026-12-15-a-cancelled-move-is-repaired-before-the-cancellation-propagates.md`.

## AlarmReceiver (Multi-action)

```kotlin
class AlarmReceiver : BroadcastReceiver(), KoinComponent {
    // goAsync() + CoroutineScope for clean lifecycle
    // Handles 4 actions
    // catch-up on BOOT_COMPLETED: watchRecentDueBefore(now, 20), fire missed then re-arm future
}
```

## JVM Desktop scheduler

`JvmReminderScheduler` is backed by `systemd --user` transient timers:

- `isSupported = schedulingAvailable && notifier.isSupported` (real capability probe). The two halves are read separately: `cancel`/`cancelByTask` need only a reachable user manager, so a unit armed while notifications worked stays stoppable after notifications break.
- The scheduling capability is made of two host facts with **different lifetimes**, and they are measured accordingly (`SystemdHostCapability`): `systemd-run --user --version` (the binary is **installed** — an installed binary stays installed, so it is measured **once**) and `systemctl --user show-environment` (the **user manager answers** — the manager belongs to the login session, comes and goes with it, so it is measured **at every check**). An installed binary without a usable user manager is reported as unsupported.
- Because the mutable half is re-read, a host that regains its user manager is able to arm timers again without an app restart, and `cancel` addresses that manager instead of answering `Cancelled` from a stale "no manager" answer.
- `JvmNotifier.isSupported` probes **both** `notify-send --version` (binary present — an installed binary stays installed, so it is measured **once**) **and** the session bus (the bus socket exists on the filesystem — an address whose transport cannot be inspected counts as present, because unverifiable is not absent — and the bus belongs to the running session, so it is checked at **every** call). It means *a notification can be attempted on this host*, **not** that one will appear: whether a notification daemon answers that bus is not measured, because a bus call would need a dependency this repository does not have and a trial notification would put a visible notification on the user's screen as the price of asking. The attempt is the proof: `post()` raises on a non-zero `notify-send` exit, the caller reports a failed delivery, and the one-shot reminder row is **kept** rather than retired.
- The Desktop notification is a plain one: `notify-send` is called with `--app-name`, the
  title and the body, and nothing else. Its replacement option is `--replace-id` (`-r`),
  and its argument is a **numeric id the notification daemon issued** — not an arbitrary
  string. The reminder tag (`reminder:<user>:<reminder>`) is not such an id, and passing
  it made the command exit non-zero, so every Desktop reminder was reported as
  undelivered. No id is invented in its place: a made-up number addresses some other
  notification, or none. Two deliveries therefore show two notifications — which is what
  two deliveries are.
- `schedule()` stops any existing unit with the same name before arming a future reminder. If the reminder time is already past due, it still stops any existing same-name unit (so a past-due reschedule cannot leave the old timer armed), creates no new timer, and then **throws `ReminderNotArmedException`** rather than returning normally. The slot catches this and rolls back: a new reminder's row is deleted and its alarm cancelled; an edit restores the previous row and re-arms its timer. There is no immediate or past notification fallback.
- Future scheduling runs `systemd-run --user --unit=... --on-calendar=@<epoch-seconds> ... <launcher> fire-reminder <reminderId> <userId>`.
- `cancel()`/`cancelByTask()` stop named units only (no host-wide enumeration). Both stops must succeed for a confirmed cancellation; a failed stop is followed by an `is-active` probe, because a missing unit (systemd exit 5) and an unreachable manager (exit 1) look identical to the stop itself. `is-active` answering inactive (3) or "no such unit" (4) is a confirmed cancellation; active (0) or no answer at all is `Unconfirmed`. A user manager that cannot be reached at all is `Unconfirmed` as well, and no command is sent in that case: the unit this app armed earlier may still be armed, so an unreachable manager is an **unknown** state and never a confirmed cancellation (FR-014). Cleanup may still delete the rows on an `Unconfirmed` cancellation — a leftover alarm that finds no row has nothing to deliver — while a reschedule may not: it would arm a second timer over a timer that may still be live.
- `JvmReminderFireCommand.parse()` parses the fire command from argv; `JvmReminderFireRunner`
  resolves the active profile before firing so profile-scoped repository reads see the row.
- `JvmReminderRearm.run()` re-arms future reminders on desktop app launch. It reads every
  candidate row again under the reminder coordinator and arms the row it read: the launch
  snapshot says which reminders exist, not the moment they fire now, so a reminder that was
  moved while the pass ran is armed for its current moment rather than for the one in the
  snapshot (arming the snapshot would replace the timer of the moved reminder and leave
  the row and the timer describing different moments).
- The re-arm **asks the alarm store what is armed before it arms anything**. An alarm that
  is already armed for this reminder and this moment is left exactly as it is: nothing is
  stopped and nothing is created. The unit name cannot answer that question — it is reused
  when a reminder is re-timed, because the id is the same — so the unit's own command line
  is read instead: the service the timer triggers runs `fire-reminder <reminderId> <userId>
  <fireAt>`, and those arguments say whose reminder the unit is and which moment it was
  armed for. A unit armed for another moment (or another reminder) is replaced, a unit
  that is not there is created, and a user manager that does not answer leaves the unit
  alone and fails the arm: an unknown state is not an absent unit. See
  `docs/decisions/2026-12-16-the-desktop-re-arm-keeps-the-timer-that-is-already-armed.md`.
- Before the re-arm replaces a unit, it stops the unit's **timer** first and only then asks
  about the unit's **service**. The timer is the only thing that starts the service, so
  once the timer is confirmed stopped no new delivery of that reminder can begin — and a
  service that started in the meantime is caught by the second look. An inactive timer does
  not mean that nothing is running: a timer that has fired goes inactive while its service
  — the delivery — keeps running, and stopping that unit kills a delivery that is on its
  way to showing the notification (the reminder then stays in the database with no
  notification). The service is therefore stopped only after it is confirmed not running;
  a running service — or a service whose state cannot be read, which is unknown, not absent
  — is left alone, the arm fails with a report of the state it found, and nothing is
  created. The re-arm does not wait for the service to finish, because the delivery may be
  waiting for the very lock the re-arm holds. The conservative policy belongs to the re-arm
  alone: an explicit `schedule()` still replaces the unit.

Limitations (current, by implementation):

- Transient timers disappear when the user manager stops (reboot, logout, `systemctl --user daemon-reload`).
- On the next app launch, `JvmReminderRearm.run()` re-arms only reminders whose `fireAt` is still in the future (`fireAt > nowEpochMs`) — the `fireAt` of the row as it is read again under the coordinator.
- Reminders whose time passed while the user manager/app was gone are skipped and are **not** delivered automatically.
- JVM Desktop has no Android `BOOT_COMPLETED`-style catch-up for missed reminders.
- Starting the app again does not replay missed notifications; it only re-arms future ones.
- If a one-shot Desktop reminder fires but `notify-send` fails, `ReminderDelivery` does not delete the row (so it is not silently lost), but there is no automatic retry path for that missed fire on Desktop; the row may remain until user action or a future product decision adds explicit retry semantics.
- Reschedule is not atomic: the old unit is stopped before the replacement is created. If the replacement arm fails (including a raced past-due refusal), the scheduler throws and the slot compensates under the shared reminder lock: for a new reminder it deletes the row and cancels the alarm; for an edit it restores the previous row and re-arms the previous reminder's timer. The stopped old unit is re-created by that re-arm; the stop-to-re-arm window remains non-atomic.
- The re-arm does not replace a timer that is already armed for the row's moment, so a
  transient systemd failure cannot take a working timer away. A timer armed for **another**
  moment is still replaced without atomicity: it cannot deliver anything (the delivery drops
  a fire whose moment the row no longer names), so the loss is not a lost notification, but
  the replacement is still created after the old unit was stopped, and the re-arm has no
  compensation for it.
- Subprocess cleanup is bounded, not a guarantee of termination. A timed-out or interrupted `systemctl`/`systemd-run`/`notify-send` child is sent SIGTERM, given a bounded grace wait, then SIGKILL and a second bounded reap wait. If even the post-SIGKILL wait does not confirm the child exited, the runner logs that the reap could not be confirmed (including the argv) and still returns the existing `-1` timeout/interrupt code; it does not wait indefinitely or claim the process is gone.
- A **repeated** interrupt during the cleanup does not cut the escalation short: an interrupted grace wait is recorded as "not confirmed", the SIGKILL step still runs, and the thread's interrupt flag is restored only after the last wait — restoring it earlier would make the next bounded wait throw at once. The interrupt stays the primary cause; the cleanup's own trouble is logged as an extra, never as a replacement for it.

Supported desktop target is Linux with a systemd user session and `notify-send`/notification daemon.

## Notification Channel

Created by `AndroidNotifier` only.

## Fake for Testing

Scheduling tests capture/fake `ReminderScheduler` (`FakeReminderScheduler`) and assert the
capability gate before persistence. Delivery logic is pure in `ReminderFireLogic`; JVM
scheduling/argv/re-arm are covered by JVM tests.

## Key Files

| File | Purpose |
|---|---|
| `shared/src/androidMain/.../core/notifications/AndroidNotifier.kt` | Posts notifications |
| `shared/src/androidMain/.../feature/reminders/AlarmManagerReminderScheduler.kt` | setAlarmClock scheduling |
| `shared/src/androidMain/.../feature/alarms/AlarmReceiver.kt` | Multi-action BroadcastReceiver |
| `shared/src/jvmMain/.../feature/reminders/JvmReminderScheduler.kt` | systemd --user timer scheduling |
| `shared/src/jvmMain/.../feature/reminders/JvmReminderRearm.kt` | Re-arm future reminders on launch |
| `shared/src/jvmMain/.../feature/reminders/JvmReminderFireCommand.kt` | Parse fire-reminder argv |
| `shared/src/jvmMain/.../feature/reminders/JvmReminderFireRunner.kt` | Resolve profile then deliver |
| `desktopApp/src/main/kotlin/com/singularity/todo/main.kt` | Desktop launch/re-arm/fire entry points |
| `shared/src/commonMain/.../feature/reminders/ReminderScheduler.kt` | Interface + capability contract |
| `shared/src/commonMain/.../feature/reminders/ReminderFireLogic.kt` | Pure fire-time content logic |
| `shared/src/commonMain/.../feature/reminders/ReminderDelivery.kt` | Shared delivery (read/post/retire) |
| `shared/src/commonMain/.../feature/reminders/ReminderMutationCoordinator.kt` | The one lock every reminder change takes |

## When to Use This Pattern

- Building reminder/notification features in a KMP app targeting JVM and Android
- Exact timing required (not approximate) — use `setAlarmClock`
- Need to survive process death and reboot
- Multi-action receiver to consolidate broadcast handling
