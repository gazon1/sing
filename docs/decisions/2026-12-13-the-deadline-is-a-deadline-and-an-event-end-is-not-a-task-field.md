---
title: "The deadline is a deadline, and an event's end is not a task field"
date: 2026-12-13
tags: [tasks, domain, calendar-sync]
status: accepted
---

## Context

`Task.endDate` carries two meanings, and two unrelated questions read and write the same
column.

| Meaning | Where it came from | What it drove |
|---|---|---|
| the end of the task's active window | `2026-10-01-startdate-vs-duedate-semantics.md` (deferred) | the rule that decided whether a task was still «active» |
| the deadline — «крайний срок» | `2026-11-12-task-detail-scheduling-surface.md` | the deadline row and the «Просрочен» marker |

The research — every writer and every reader of the column — says something narrower than
the collision sounds:

**Writers of `end_date`:**

1. the «Крайний срок» row on the task detail screen — the deadline. It is the only surface
   the *user* writes the field through; the sync writes it too, but the user never asked
   for that.
2. `import-cli` — the old app's `deadline` field, which was a deadline too.
3. the Google sync — the end of the calendar event it mirrors.

**Readers of `end_date`:**

1. the rule that decided whether a task was still «active» — the end of the window.
2. the deadline row — the deadline, and the «Просрочен» marker with it.
3. the Google sync — the end of the event, in both directions.

**Nobody else.** The system-calendar export writes `dueDate` and `dueTime` and gives every
event a fixed one-hour length; no query filters on `end_date`; and the «active» rule had
no production caller at all — only tests called it, so it never actually filtered a list.

So there is no «active window end» *feature* to preserve — no surface ever set one, and the
rule that read it never filtered anything. There is a deadline, and there is the end of a
Google event. The collision is real, and it has two symptoms:

- a task whose deadline has passed stops being «active»: the same date says *late* on the
  detail row and *gone* to the window rule, so the task that is late cannot be found in the
  list that is meant to show it;
- the deadline and the event's end overwrite one another on every sync round — the
  deadline is pushed to Google as the end of the event, and the end of the event comes back
  as the deadline.

## Idea

Three ways out, and the third is the one the issue warns about.

1. **One concept, one field.** `endDate` is the deadline. The end of a calendar event is not
   a task fact and keeps its own place — the sync shadow. No schema change, no data copy.
2. **Two fields.** Add `deadline` and keep `endDate` as the window's end. A schema bump, a
   backup version, and a copy of the existing values — whose meaning has to be classified
   before the copy can be honest.
3. **Keep both meanings in one field and let each reader pick.** The cheapest of all and the
   worst: every reader has to know which of the two meanings it is looking at, which is the
   definition of the bug.

## Decision

**1. `Task.endDate` is the deadline, and nothing else.** The bound by which the work has to
be done. A bound that has passed makes the task *overdue*, not *gone*.

- The deadline is read by exactly one rule: `TaskComputed.isDeadlineOverdue` — a deadline
  before today, on a task that is not finished. A finished task is never overdue.
- No rule removes a task from a list because a date went by. What takes a task out is that
  it is finished, that it is in the trash, or that its work has not started yet.
- The «active window» as a concept is gone. The rule that used to answer it answered one
  narrower question — *has the work started?* — and had no production caller; it is now
  named after that question (`TaskComputed.hasWorkStarted`) so the name cannot promise more
  than the rule delivers.
- `Task.endTime` is the deadline's time, and it belongs to the deadline: clearing the
  deadline clears the time with it, so no task carries a time that belongs to nothing.

**2. The end of a calendar event is not a task field.** The Google sync stops mapping the
event's end onto `Task.endDate`, and stops writing `Task.endDate` back as the event's end.

- The event's **start** is the task's due date and time.
- The event's **end** stays with the event. The sync shadow records it, and every write
  carries the agreed end, so the app cannot shorten a meeting on the user's calendar.
- The **deadline** is not exported to Google at all. A deadline is a promise the user makes
  to themselves, Google Calendar has no field for one, and writing it as an event's end put
  an event running to the deadline on the user's calendar for every task that had one.

**3. No new field, no migration, no data copy.** The persisted shape of the task does not
change: the column, the backup payload, the sync allow-list and the legacy importer all keep
the field they have. What changes is what the field means, and that is what a decision is
for. The values that are already there are ambiguous — a deadline the user set and the end
of an adopted Google event look the same — and they are kept byte-for-byte rather than
classified by guesswork.

**4. A new event gets an end, and the end comes from the app's own window rule.** Google's
API rejects an event that has a start and no end, and it does not invent the end: an insert
without one is a rejected request, not an event. So an event the app creates always carries
both, and the end comes from the rule the device calendar already uses — an hour for a timed
task, the day for an all-day one, and today for a task with no date of its own. That rule
lives in one place (`DefaultEventWindow`), so the two calendars cannot drift apart.

This is the app's own convention, not a claim about the user's day: it applies to an event
the app *creates*, and it stops there. An event that already exists keeps the end it has —
Google's, or the last agreed one — and the app never shortens it. The one exception is a
change of *kind*: when an event stops being all-day or starts being all-day, the old end
cannot be carried over (a moment is not an exclusive day, and a day is not a moment), so
the new end comes from the window rule.

**5. The shadow records what Google holds, not what the app sent.** A write is a request,
not a result: Google may normalise a title or a time zone. The shadow therefore records the
event as it was stored after the write, so the next pass compares against a state that is
actually there. Recording the request instead would make every later pass see a difference
that does not exist. A write that *failed* records nothing: the shadow keeps the state that
was there, so the next pass still sees the difference it has to write.

**6. A calendar boundary is a calendar day or a moment, and the type says which.**

An all-day event does not begin at a moment — it begins at a *calendar day*, and that day
is the same day in every time zone. Representing it as an instant forced two wrong
conversions: writing one took the local midnight of the device's zone and truncated its UTC
rendering (so in UTC+4 the event landed on the previous day), and reading one took Google's
`2026-09-16` as a moment in the device's zone (so in UTC-7 it arrived on the previous day
again). `EventBoundary` therefore has two shapes — a day and a moment — and the conversions
happen once, at the boundary that needs them: the JSON on the Google side, the device
calendar on the other.

Google's own convention is kept: the end of an all-day event is *exclusive*, so an event on
the 16th ends on the 17th, and that is the end the app writes when it creates such an event.

## Rationale

**Why not two fields.** The cost of the second field is not the column — it is the copy.
The values already in `end_date` are two kinds of thing, and the two kinds cannot be told
apart afterwards: a task the user gave a deadline and then pushed to Google has the same
shape as a task pulled from Google, and a migration that separates them has to guess which
copy of a shared date was the user's. A bulk copy without that evidence is exactly what the
issue forbids, and the copy would have to be wrong for one of the two kinds. The second
field would also have had no writer: with the deadline row writing `deadline`, nothing in the
app would write the window's end any more, so the column would exist to be read by one rule
and to be migrated.

**Why the deadline is not the end of a window.** The product has three dates the user can
set: the due date (when the work should happen), the start date (when the work may begin) and
the deadline (by when it must be done). The deadline is a promise, not a tombstone: it can
be broken, and a broken promise is still work to do. Reading it as «the window is over»
made the overdue task the one task the app could not find — the list meant to show late work
hid it. A task leaves the lists because it is finished or trashed, and for no other reason.

**Why the event's end is not a task field.** A task is a thing to do; an event is a thing on
a calendar, and how long it lasts belongs to the calendar. The app never showed it: the
calendar screen gives every task a fixed length and the detail screen has no row for an
event's end. Modelling it on the task bought nothing, and it cost the deadline its meaning.

**Why the deadline is not exported to Google.** The mapping has to be one-to-one or it is a
lie in one direction or the other. The event's start is the task's due date; the event's end
is Google's; the deadline is the app's. A deadline that became an event's end was read back
as a deadline on the next pass, which is how a meeting became a promise the user never made.

**Why the boundary is typed.** A boolean beside an instant is a promise that the two agree,
and nothing checks it. Two wrong conversions followed from that unchecked promise: an
all-day event that was a moment at local midnight lost a day on the way out, and Google's
date-only value, read as a moment, lost a day on the way in. A type makes the kind
impossible to disagree with, and puts the conversion in one place per side of the wire.

## The existing data

What the field holds today, and what it holds after this decision:

| What wrote it | What it meant | What it means now |
|---|---|---|
| the «Крайний срок» row | the deadline | the deadline |
| `import-cli` (the old app's `deadline`) | the deadline | the deadline |
| the Google sync (the event's end) | the length of an event | the deadline |

The third row is the cost of this decision, and it is a real one: a task the user adopted
from Google Calendar carries the meeting's end in the field that now means the deadline, so a
meeting that is over reads as «Просрочен».

The two kinds cannot be told apart afterwards — a task that was pushed to Google has the same
shape as one that was pulled from it — so no migration separates them, and a guess would move
the user's own deadlines rather than the app's borrowed ones. What is left is one tap: the
deadline row clears it, and clearing it costs nothing, because the app no longer sends the
deadline to Google and the event keeps its end in the shadow. The values are kept as they
are — byte-for-byte, through backup, restore and import — because «we do not know which
kind this is» is a reason to keep the value, not a reason to delete it.

## Consequences

- The deadline has no gate that removes a task from a list, and the tests that asserted one
  changed.
- The Google sync no longer writes the event's end onto the task, and no longer writes the
  task's deadline onto the event. The event's end survives in the shadow, and every write
  carries it.
- A task's Google event no longer runs to the deadline. A new event's end comes from the
  app's window rule — the same one the device calendar uses — and an event that already
  exists keeps the end it has. The app has no opinion about how long the thing on the
  calendar lasts; it only has one about the event it creates.
- An insert always carries a start and an end, because Google rejects a request without
  both. A patch carries the end the event has, and never carries the *absence* of an end:
  `"end": null` is a command to clear the end of a meeting on the user's calendar.
- An all-day event keeps its calendar day in every time zone, on the way in and on the way
  out, and its end stays the exclusive next day.
- The persisted format is unchanged: no schema version, no backup version, no allow-list
  change, no importer change. Backup payloads v1–v9 and Room schema 56 keep their shape;
  the field they carry now means the deadline, and this decision says so.
- The deferred ADR `2026-10-01-startdate-vs-duedate-semantics.md` keeps its open question —
  what a start date means against a due date — and loses its `endDate` clause: there is no
  window's end any more, only a deadline.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/logic/Computed.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/domain/model/EventBoundary.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/domain/logic/GoogleEventTaskMapper.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/domain/logic/GooglePushPlanner.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/domain/logic/DefaultEventWindow.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/data/google/GoogleEventJson.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/sync/GoogleTaskApplier.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/sync/GoogleSyncEngine.kt`
- `core-domain/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/model/Task.kt`
- `docs/decisions/2026-11-12-task-detail-scheduling-surface.md`
- `docs/decisions/2026-10-01-startdate-vs-duedate-semantics.md`
- Issue #2904
