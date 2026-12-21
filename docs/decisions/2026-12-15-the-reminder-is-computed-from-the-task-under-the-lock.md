---
title: "The reminder is computed from the task under the lock"
date: 2026-12-15
tags: [reminders, tasks, concurrency]
status: accepted
---

## Context

The task detail screen sets a reminder by counting back from the task's due moment. The
reminder write takes the shared reminder lock, so it waits for the calendar sync — which
moves the task and its reminders — to finish.

The task itself used to be read *before* the wait, from the screen's task flow. The lock
made the *owners* serial; it did not refresh a value that had been read before it was
taken. So the confirmed interleaving was:

1. the screen holds the task as it was when the screen loaded;
2. the sync takes the lock, moves the task's due moment and moves its reminders;
3. the screen takes the lock and computes a reminder from the *old* due moment — a
   reminder the user never chose, at a moment the task no longer has.

The screen's flow is a snapshot of a load that happened when the screen opened. It is not
a source of truth for a write, and it can be older than the repository.

## Idea

1. **Re-read the task after taking the lock, from the flow.** The flow is updated when the
   screen's own load completes, but not necessarily by the sync.
2. **Read the task from the repository, inside the lock.** The repository is where the
   sync wrote the moved task, so it is the freshest statement of the due moment.
3. **Take the lock before reading the task, in every caller.**

Option 1 keeps the flow as the data source, which is the problem: the flow is a UI
snapshot, and the sync does not necessarily push into it before the slot's coroutine runs.

## Decision

**The reminder slot reads the task from the repository, inside the lock.** The screen's
task flow is no longer a data source for the write at all — the slot does not take it.

**Everything the reminder is derived from comes from that one snapshot:** the due date and
time, the past-due check, the fire moment, the previous reminder that an edit replaces,
the row that is written, the alarm that is armed, and the compensation when the arm fails.

**A task that is gone gets no reminder.** There is no due moment to count back from, and a
reminder without a task is a row nobody can explain.

## Rationale

**Why the repository and not the flow.** The lock exists to serialize the sync against the
screen. The sync writes the task through the repository. So the repository is the state
the lock protects, and reading it inside the lock is what makes the read part of the
critical section. The flow is what the screen last loaded — a display concern.

**Why the whole computation is inside the lock.** A reminder is a row *and* an alarm, and
both are derived from the task's due moment. Reading the task outside the lock and
computing inside it would still use a stale due moment, and the past-due check would be
about a moment that has passed away.

**Why a missing task writes nothing.** The alternative — a reminder with no task — is a
row that fires at a moment nobody chose and a notification with no task behind it. The
slot has nothing to fall back on: the row is derived from the task, and there is no task.

## Consequences

- A reminder set while the sync is moving the task counts back from the moved due
  moment, not from the one the screen happened to load.
- The slot no longer takes the screen's task flow, so the screen and the repository can
  disagree without producing a reminder that follows the screen.
- A task deleted while the slot waits produces no reminder, and no row that outlives it.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskRemindersSlot.kt`
- `docs/architecture/reminders-and-notifications.md`
