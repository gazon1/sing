---
title: "A task leaves the lists with its reminder rows"
date: 2026-12-15
tags: [reminders, tasks, lifecycle]
status: accepted
---

## Context

`TaskRepository.softDelete` is a soft delete: it writes `archivedAt` on the **task** row and
touches nothing in the reminder store. The task's reminders are separate rows, owned by the
reminder repository.

The deletion path cancelled the task's alarms and then soft-deleted the task, on the
assumption that the reminder rows go with the task. They do not. So after a delete:

- the reminder row was still there, and the task detail screen's reminder list — which
  watches by task id — could still show a reminder for a task that is gone;
- an alarm the platform could not confirm as stopped (`ReminderCancelOutcome.Unconfirmed`)
  still had a row to deliver, and `ReminderDelivery` deliberately shows a generic
  `Task Reminder` notification when the task is missing — so the user got a notification
  for a task they had deleted.

Archiving took the same repository call but not the same cleanup: it went straight to the
soft delete, so an archived task kept its reminders armed.

A series was a third copy of the same step. `TaskWriter.archiveSeries()` archives the
members through the task dao — a soft delete of task rows that touches nothing in the
reminder store — so the reminders of every member stayed armed and deliverable, attached
to tasks the user can no longer see in the active lists.

## Idea

1. **Cancel the alarms, then soft-delete the task.** The alarm that cannot be confirmed is
   the platform's problem; the row deletion is ours.
2. **Delete the rows too, under the reminder lock.** Stop the alarm, delete the rows, then
   soft-delete the task.
3. **Treat an unconfirmed cancellation as a failure of the cleanup.** Refuse the deletion
   until the platform confirms the alarm is gone.

Option 1 leaves the row behind, which is the whole problem. Option 3 makes the task
undeletable whenever the user manager is unreachable — a cleanup that always fails makes
the operation it cleans up after impossible, and the user could never remove a task whose
alarm the platform stopped tracking.

## Decision

**Deletion and archiving are one step, and it removes the alarms *and* the rows.** Both
call the same `removeReminders`, under the shared reminder lock: `cancelByTask` first, then
`deleteByTask` on the reminder repository.

**An unconfirmed cancellation does not keep the rows.** The row is what makes a leftover
alarm harmless: an alarm that fires afterwards finds no row and shows nothing. Deleting
the rows is therefore the safe half of the cleanup, and it is the half that honours the
user's intent — a reminder they removed must not be able to deliver again.

**A failed row deletion keeps the task.** The rows are the thing that makes the leftover
alarm harmless, so a failure there is reported as an error and the task is *not*
soft-deleted: the task stays where the user can see it and try again. A task that is gone
while its reminder row is still there is a reminder the user can neither see nor remove.

**The soft delete happens only after the reminders are gone.** The order is: stop the
alarms, delete the rows, soft-delete the task.

**The cleanup and the soft delete are one critical section.** The reminder lock is taken
once and held across the cleanup *and* the write that follows it. A cleanup that released
the lock before the write would leave a window in which another owner — the reminder
sheet, the calendar sync — could write a reminder for a task that is on its way out, and
that reminder would outlive the task. The lock is not reentrant, so it is taken exactly
once: by the shared cleanup collaborator (`TaskReminderCleanup`), which holds it across
the cleanup *and* the write. Every destructive path goes through that collaborator, so
there is one implementation of the rule — and one place that diagnoses the one case
worth diagnosing, the platform that could not confirm a cancellation.

**A series is the same step, once more.** The members are read from the repository, and
their reminders are removed under the same reminder lock — one critical section for the
whole batch, because the lock is not reentrant and the series is archived in one
transaction. The members are read *inside* the lock, because a list read before the lock
is a list that may already be stale when the lock is finally taken. The archive happens
only if that cleanup succeeded: a series that went away while its reminders stayed behind
is a set of reminders the user can neither see nor remove.

**The undo restores the tasks, not the reminders.** The reminders were removed on purpose,
and a restore that silently re-armed them would deliver notifications for occurrences the
user has already been reminded about. A restored task is a task without a reminder until
the user sets one again — the same contract the single delete and archive already had.

**The agenda deletes the same way.** The agenda screen deletes tasks too — one at a time
and in bulk — and it used to soft-delete the task rows and nothing else, so the reminders
of the deleted tasks stayed armed and deliverable. It now goes through the same
`TaskReminderCleanup` collaborator, which owns the lock: the cleanup and the write are
one critical section there too, in the same order, with the same outcomes. A bulk delete
takes the lock once for the whole batch — the lock is not reentrant, and a lock per task
would leave a window in which a reminder for a still-active task could be created between
the cleanup and the delete.

## Rationale

**Why the row deletion decides the outcome.** The two halves fail differently. The alarm
belongs to the OS scheduler, and the platform may be unable to say whether it is gone — the
platform's uncertainty. The row belongs to us, and it is the half that decides what a
leftover alarm can do: nothing, if there is no row. So the platform's uncertainty is
absorbed by deleting the row, and our own write failing is what blocks the deletion.

**Why a failed cleanup blocks the deletion instead of being reported and ignored.** The
failure mode of ignoring it is a task the user deleted whose reminder still delivers. The
failure mode of blocking it is a delete the user has to retry. The second is visible and
recoverable; the first is a notification for a task that no longer exists, and it comes
back every time the leftover alarm fires.

**Why archive is the same path.** Archiving is the task leaving the active lists, and an
alarm that outlives it fires for a task the user can no longer see there. Two
implementations of one destructive lifecycle step are two contracts, and they drift.

## Consequences

- A deleted or archived task has no reminder rows, so nothing is left to deliver and the
  screen shows no reminder for it.
- A platform that cannot confirm a cancellation no longer blocks the delete.
- A failure to delete the rows leaves the task alone and reports the error — the delete is
  retried rather than half-done.
- The soft delete no longer implies the reminders are gone by itself: every destructive
  path has to say so.
- An archived series has no reminder rows either, and the series' members' alarms are
  stopped before the archive.
- A failed cleanup of a series keeps the series, exactly as a failed cleanup keeps a
  single task.
- The cleanup and the write that follows it are one critical section, so no reminder can
  be created for a task between the moment its reminders are removed and the moment it
  leaves the active lists.
- There is one implementation of the cleanup rule, and every destructive path uses it.
- A task deleted from the agenda leaves no reminder rows either, and a failed cleanup
  there keeps the task.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskLifecycleSlot.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/agenda/presentation/viewmodel/AgendaTaskDeletion.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/ReminderDelivery.kt`
- `docs/architecture/reminders-and-notifications.md`
