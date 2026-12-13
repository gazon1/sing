---
title: "The sync state belongs to one calendar, and the shadow moves only what was applied"
date: 2026-12-13
tags: [calendar-sync, sync]
status: accepted
---

## Context

The Google sync keeps a *shadow* per event: the ancestor — what the app and Google last
agreed on — plus the event id, the calendar, the revision and the task the event belongs
to. Everything downstream is derived from it: the three-way merge compares the task, the
remote event and the ancestor, and the push planner reads the shadows to decide what still
has to be created.

Two things about that state were wrong, and both of them lose data quietly.

**The shadow moved even when the change was lost.** The merge decides two things at once:
which fields the app pushes to Google, and which fields Google pushes down into the task.
The second half is a write to the app's own tables, and it can be refused — a locked row, a
failed transaction. The result of that write was not read. The pass went on to record the
remote change in the shadow, which is what the next pass compares against. So the next pass
found nothing to do, the remote change was never applied to the task, and there was nothing
left to retry it: the user's edit in Google was gone, with no error anywhere.

**The state was not scoped to the calendar it belonged to.** The shadow table is keyed by
`(user, event)`, and a Google event id is unique *inside* a calendar, not across them — the
same id can name one event in the user's work calendar and a different one in their
personal calendar. The reads did not ask which calendar a row belonged to, the sweep at the
end of a pass deleted every row of the profile that was not in the pass's own live set, and
the push planner indexed the whole profile's shadows by task id. A task that was already
on the work calendar therefore looked synced when the personal calendar was synced — so no
event was created there — and a pass over one calendar could delete the other calendar's
mappings, which is how the next pass over that calendar creates the user's events a second
time.

Both are the same mistake seen twice: a piece of state was treated as if it were bigger
than the thing it describes. The shadow describes *one event on one calendar*, and it may
only record what actually happened to it.

## Idea

1. Make the result of the local write part of the protocol that moves the shadow. A change
   that was not applied does not move the ancestor; the next pass sees it again and applies
   it.
2. Scope the sync state to `(user, calendar)`. Reads, the sweep and the planner all ask
   which calendar they are about.

## Decision

**1. The shadow advances only for a change that was applied.** The pass reads the applier's
result. A refused write is counted as a failure, and the ancestor keeps the value it had
for the fields the merge wanted to apply — so the next merge still sees the remote change
and tries again. A write to a task that no longer exists, and a write that changed nothing,
are not failures: there is nothing left to write to, and the ancestor moves on.

The shadow may still record what Google holds for the fields that were pushed — Google did
accept those. The ancestor is per field, so a pass can write Google's state for one field
and keep the old ancestor for another. That is the point: the ancestor is the *common
ground*, and a field the two sides have not agreed on yet has no common ground to record.

**2. The sync state is scoped to one calendar.** The shadow row knows its calendar, and
every read asks for it. The sweep at the end of a pass removes only the rows of the calendar
the pass read. The push planner is given the calendar it is planning for and reads only that
calendar's shadows.

**3. The write carries only the fields the merge pushed.** A field the merge decided to
apply to the task is Google's until the task has it; sending the task's stale copy would
undo the remote edit that is being applied a moment later. A field the merge held back as a
conflict is not the app's to write. This is what a write about one field means.

**4. The shape of the storage does not change.** The table keeps its primary key
`(user_id, event_id)` and its columns; a query that asks for a calendar is a query, not a
migration. Room schema 56, the backup payloads and the import path are untouched.

## Rationale

**Why the result of the write has to be read.** The shadow is not a log of what the app
intended; it is the ancestor the next merge reasons from. Recording a change that was not
applied makes the two sides look reconciled when they are not, and the merge has no way to
know that: it is asked «did anything change since the ancestor?», and the answer it gets is
«no». The cost of the mistake is the user's data and no error message — the worst kind of
failure there is. Reading the result costs one branch.

**Why per field.** The ancestor is a common ground, and a common ground exists only where
the two sides agree. Google accepted the pushed title, so the title has a common ground
now; the task did not take Google's description, so the description has none, and the next
pass has to offer it again. A shadow that recorded the whole event would record the second
one too.

**Why the state is scoped to the calendar.** The sync already runs one calendar at a time:
the cursor is per `(user, provider, calendar)` and the coordinator reads the calendar the
user picked. The shadow was the one piece of state that did not know it, and it is the piece
the merge trusts. Two calendars are two sets of events, and the same id in both is a
coincidence of numbering, not an identity.

**Why the planner is given the calendar rather than a filtered list.** One place decides
what the planner may see. Filtering at the call site would leave the planner itself free to
be handed a list from anywhere, and the next caller would not filter it.

**Why several shadows of one task are decided by time.** A task can have more than one row
— an interrupted insert, an adopted orphan. The plan must not depend on the order the table
happens to return the rows in, so the most recently written row speaks for the task and the
event id breaks a tie.

## Consequences

- A remote change whose write into the task was refused is applied by the next pass, and
  the pass that failed says so.
- The pass result counts the tasks a remote change rewrote, which it did not before.
- A pass over one calendar cannot delete another calendar's mappings, and cannot read them
  either: the event of one calendar is not the event of another that happens to share its
  id.
- A task that is on one calendar and not on another gets its event in the calendar being
  synced — the calendars are independent, and a shadow in one of them says nothing about
  the other.
- A write about one field no longer carries the task's stale copy of another.
- The stored shape is unchanged: no schema version, no backup version, no migration. The
  queries ask for a calendar; the rows still say which calendar they belong to.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/sync/GoogleSyncEngine.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/sync/GoogleTaskApplier.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/domain/logic/GooglePushPlanner.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/domain/logic/BidirectionalMerge.kt`
- `core-database/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/data/GoogleSyncEntities.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/calendarSync/sync/GoogleSyncApplyFailureTest.kt`
- `shared/src/commonTest/kotlin/com/singularity/todo/feature/calendarSync/sync/GoogleSyncCalendarIsolationTest.kt`
- `docs/decisions/2026-12-13-the-deadline-is-a-deadline-and-an-event-end-is-not-a-task-field.md`
- Issue #2904
