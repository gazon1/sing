---
title: "The local calendar is point-in-time until a duration exists"
date: 2026-12-15
status: accepted
tags: ["calendar", "domain", "tasks", "research"]
---

## Context

Issue #3602 asked whether the local calendar should get an overlap-column layout
like XCalendar's. Before any layout, the calendar needs something to lay out: an
interval has a start and an end. The local task calendar does not have one.

What a task carries today (`Task.kt`):

| Field | Meaning | Not a calendar interval |
|---|---|---|
| `dueDate` / `dueTime` | when the work should happen (a point) | start only; `dueTime == null` means all-day |
| `endDate` / `endTime` | the deadline — «крайний срок», by when the work must be done | a promise bound, not "this event ends now" (ADR 2026-12-13) |
| `estimateMinutes` | effort to complete the work | how long the work takes, not how long it occupies the calendar |
| (none) | — | there is no duration / event-end field |

What the calendar renders today (`CalendarTaskUi`, `CalendarTaskMapper`,
`TimeGridView`):

- `CalendarTaskUi` holds `startTime` (= `task.dueTime`) and an `endTime` slot
  that the mapper always sets to `null`. That field has a documented meaning:
  «the deadline's time, from `Task.endTime`» — not an undefined event end.
  Nothing reads it as an interval.
- An all-day task (`dueTime == null`) goes to the all-day strip. A timed task is
  placed in the hour row matching `startTime.hour`. There is no end hour, no
  height proportional to duration, and no overlap geometry — timed tasks in the
  same hour stack vertically inside one fixed 64 dp row.
- The mapper's date is `task.dueDate ?: today` — a task with no `dueDate` falls
  back to the current date the mapper is given (`CalendarViewModel` passes the
  clock's current date). This is a placement fallback inside the mapper, not a
  rule that every dateless task enters the calendar: which tasks are shown at
  all is decided by the query the view model runs (`TaskFilter.ByDateRange`).
- Month grid shows day cells with task markers/chips; it also has no interval.

What already exists for external calendars (`DefaultEventWindow`,
`CalendarEventMapper`, `GoogleTaskApplier`, device-calendar path):

- `DefaultEventWindow` gives a created calendar event an end: 1 hour for a timed
  task, next-day exclusive for an all-day task, today for a dateless task. It is
  an adapter convention so CalendarProvider/Google accept an event (both require
  an end). ADR 2026-12-13 states this is "the app's own convention, not a claim
  about the user's day" and applies only to an event the app *creates*; an
  existing event keeps its own end in the sync shadow.
- The Google sync shadow (`CalendarSyncEvent.startMs/endMs/allDay`,
  `EventBoundary` Day/Moment) records the external event's interval because
  Google owns it. That shadow is not a local-task duration model.

Accepted decisions that constrain this one:

- `2026-12-13-the-deadline-is-a-deadline-and-an-event-end-is-not-a-task-field.md`
  (accepted): `endDate/endTime` is the deadline; event end is not a task field;
  no new field, no migration, no data copy; the deadline is not exported as an
  event end.
- `2026-10-01-startdate-vs-duedate-semantics.md` (deferred): start/due semantics
  are still an open product question; it does not define a duration.

## Decision

**Duration-bearing / time-blocked local calendar items are not in product scope
now.** The local calendar remains a point-in-time view: a task is placed at its
due date/time — falling back to the current date when it has no due date — or in
the all-day strip when it has no time. No interval is modeled, stored, or
implied.

**Overlap-column layout is explicitly deferred.** There is no interval to lay
out, so an overlap algorithm would invent duration semantics the model does not
have. Do not add an overlap/column layout for point-in-time items (stacking
items that share an hour is the current, sufficient behavior). This issue is
closed as not planned once this decision is recorded.

## Questions settled

1. **Does the local calendar need time-blocked tasks, or are point-in-time
   due-time markers sufficient?** Point-in-time markers are sufficient for the
   current product. A time-blocked task ("occupies 14:00–15:30 on my calendar")
   is a different concept from a task with a due moment and from an effort
   estimate. No product decision asks for it today.

2. **If duration is needed, is it a property of a task, a separate calendar
   event, or a transient display rule?** Not in scope, so no model is adopted.
   The candidates and their costs are recorded so a future decision starts here,
   not from scratch:
   - *Task field (duration/end)* — rejected by default: ADR 2026-12-13 already
     ruled "event end is not a Task field" and "no new field, no migration, no
     data copy". Reopening requires superseding that ADR with evidence the
     meaning is distinct from deadline and from effort.
   - *Separate calendar event / time-block entity* — plausible future shape,
     because it keeps "a thing to do" separate from "a block on a calendar"
     (the same boundary the Google sync already uses: task ↔ external event with
     its own end). Would need its own model, identity, lifecycle, and UI.
   - *Transient display rule (e.g. render as 1h)* — only acceptable as an
     explicit, named display convention, never as stored truth. It would make
     blocks *look* time-blocked without a user-owned duration; easy to confuse
     with real scheduling. `DefaultEventWindow` is exactly this class of rule
     and is confined to external-calendar adapters for that reason.

3. **Should an existing task create a calendar event with a default duration,
   and if so, is that duration user-configurable or only an external-sync
   adapter default?** For external/system calendar sync: yes, a created event
   gets a default end because the provider requires one; the default comes from
   `DefaultEventWindow` (1h timed / next-day all-day / today for dateless) and
   is an adapter default, not user-configurable and not a local-calendar
   contract. For the local Sing calendar: no — there is no calendar-event object
   to create, and the default must not be applied to local rendering.

4. **How do recurring tasks, all-day items, cross-midnight events and time-zone
   changes behave?** Under the current (point-in-time) model:
   - *All-day* — `dueTime == null` → rendered in the all-day strip on `dueDate`;
     no duration. A task with no `dueDate` at all lands on the current date
     (`dueDate ?: today` in the mapper). (External all-day events use
     exclusive-next-day end per `EventBoundary.Day` / `DefaultEventWindow`, but
     that is the external-event contract, not a local task interval.)
   - *Timed* — rendered at `dueTime` on `dueDate` (`dueDate ?: today` when the
     task has no due date); no end, no cross-midnight span.
   - *Recurring* — recurrence is a reminder/series concern; each occurrence is
     placed by its due date/time like any other task. No per-occurrence
     duration.
   - *Time zone* — `dueDate`/`dueTime` are local calendar values on the task
     (no zone stored). A future duration/interval model would have to define
     whether a block is anchored to local time or an absolute instant and how it
     shifts across zones/DST; this is unresolved by design until duration is in
     scope.

5. **What should happen to existing tasks and external Google events if the new
   concept is introduced?** No new concept is introduced. If a future decision
   introduces one, it must ship a compatibility plan before implementation (see
   below); no silent reinterpretation of existing data.

## Invariants (kept)

- Do not reinterpret `endDate` / `endTime` as event end.
- Do not use `estimateMinutes` as event duration.
- Do not use `CalendarTaskUi.endTime` as a duration or as the end of a calendar
  event. Its documented meaning is the deadline's time (`Task.endTime`); giving
  it a different meaning would require a change to the domain model and a
  separate architecture decision, not a re-interpretation of this field.
- Do not silently apply `DefaultEventWindow` to the local calendar.
- Keep the mapper's existing placement fallback: a task without `dueDate` is
  placed on the current date (`dueDate ?: today`). It does not widen which
  tasks the calendar shows — that stays with `TaskFilter.ByDateRange`.
- No Room column, backup field, sync allow-list entry, or importer mapping for a
  duration/end concept before a product decision and compatibility plan exist.
- No overlap algorithm for point-in-time items.

## If this is revisited (prerequisites for a future "in scope" decision)

A future implementation issue may be created **only after** a decision that puts
duration in scope. That decision must:

- name the authoritative model (task field vs separate calendar event/time
  block) and the user-facing create/edit behavior;
- define time-zone and all-day boundary semantics (local vs instant, DST,
  cross-midnight, exclusive end for all-day — align with `EventBoundary` where
  the concept is the same);
- if persistence is required, enumerate impacts before code: Room migration
  (new column/entity, default for existing rows, migration test), backup payload
  version/field, sync allow-list, legacy importer mapping, and data
  classification / conflict rules (see `docs/decisions/2026-12-13-...`,
  `docs/PLATFORM-REFERENCE.md`, `backup` / `calendar-sync` architecture docs);
- state migration for existing tasks and existing external Google events
  (default duration? none? opt-in?) with no silent backfill that fabricates a
  duration the user never chose;
- only then spawn a separate implementation issue for a **pure interval-layout
  algorithm** with half-open boundary rules `[start, end)`, deterministic
  tie-breaking, and property-style tests (no UI, no persistence in that issue).

## Consequences

- The local calendar stays honest about what it knows: a due moment, not a
  block. No fake 1-hour blocks, no guessed ends.
- `DefaultEventWindow` remains confined to external-calendar adapters; do not
  reuse it for local rendering.
- Overlap-column layout (XCalendar-style) is deferred with a clear gate: a real
  interval model first.
- `CalendarTaskUi.endTime` is documented as the deadline's time (from
  `Task.endTime`), and the current `CalendarTaskMapper` passes `null` for it —
  the field is therefore not a source of a local event end. Its meaning is not
  up for re-interpretation: using it as a duration or as the end of a calendar
  event would require a change to the domain model and a separate architecture
  decision.

## Links

- Issue: https://github.com/gazon1/sing/issues/3602
- `docs/decisions/2026-12-13-the-deadline-is-a-deadline-and-an-event-end-is-not-a-task-field.md`
- `docs/decisions/2026-10-01-startdate-vs-duedate-semantics.md`
- `core-domain/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/model/Task.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/domain/model/CalendarTaskUi.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/domain/logic/CalendarTaskMapper.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendar/presentation/components/calendar/TimeGridView.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/domain/logic/DefaultEventWindow.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/domain/model/EventBoundary.kt`
