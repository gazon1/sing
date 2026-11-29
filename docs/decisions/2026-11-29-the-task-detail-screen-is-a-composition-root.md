---
title: "The task detail screen is a composition root"
date: 2026-11-29
status: accepted
tags: [ui, compose, tasks, refactor]
---

# The task detail screen is a composition root

## Context

`TaskDetailContent.kt` was 1,278 lines with a single composable, and it
suppressed `LongMethod`, `CyclomaticComplexMethod` and `FunctionSignature`. The
suppressions described a screen that had outgrown one function: lifecycle-aware
state collection, the coordinator's event channel, notification and snackbar
routing, the undo offers, IME-aware Back, the draft flush on pop, the file
picker, the notification permission, the loading and error branches, the editor
and the task's own sections were all in one body.

Two of the three suppressions were load-bearing. The third was not: a probe
with the `FunctionSignature` suppression removed reported no ktlint violation —
the rule had already been satisfied by the parameter list, and the suppression
had outlived the problem it described.

The screen also carried a hazard that the size hid — but the hazard was
already gone by the time this work started. `coordinator.events` is a channel,
and a channel has one consumer: two collectors of it split the events between
them, and each collector keeps only the ones it recognises. The screen used to
have two — one for the "saved" message and one inside `NotificationHost` — so
whether the undo toast appeared was a matter of which collector the event
landed in; the delete flow measured it landing wrong, and after "Удалить" the
undo toast was not on the screen at all.

That was fixed before this work: `8db61c602f` (2026-10-22, "the task detail
collects its events once", recorded in
`docs/decisions/2026-10-22-an-event-bus-has-one-consumer.md`). The base of this
change already collects `coordinator.events` once and feeds `NotificationHost`
a separate channel of already-mapped notifications.

So this change does not fix that bug — it keeps the invariant and gives it an
owner. A decomposition that moves the collector without saying who owns it
leaves the next reader free to add a second one, and the compiler will not
stop them.

## Idea

A screen whose body holds every responsibility is not a screen; it is a
workspace. The screen should say *what the screen is made of* and delegate the
parts. A single owner per event flow is not a detail of the implementation —
it is the reason the undo toast keeps working.

## Decision

**Four files, four owners.**

- `TaskDetailContent.kt` — the screen: the composition root, the screen's own
  state, the one collector of the coordinator's events, the loading / error /
  loaded selection and the sheets over the editor.
- `TaskDetailEditor.kt` — the editor: the model and the callbacks the editor
  draws with, and the composition of `TaskEditorContent`.
- `TaskDetailSections.kt` — the task's own sections: the related tasks, the
  checklist, the subtasks, the attachments, the backlinks, the series card,
  the timer and the logbook.
- `TaskDetailOffers.kt` — the screen's offers: the first-run banner and the
  pending AI proposals.

The extra files are not a line-count target: each names a thing with an owner.
The editor is the card with the rows of a task; the sections are the task's own
content; the offers are what the screen offers the person who opened it; the
screen is the thing that wires them together.

**The offers belong to the screen, not to the editor.** A review of the first
split found the editor assembling two things that are not the editor's: the
first-run banner and the pending AI proposals. They are not fields of a task
and the editor does not decide whether they exist — the coordinator's extras
do. So the screen reads the extras, builds the slot and hands it to the editor,
which only draws it. The slot's place on the screen (under the title and the
description, above the attribute rows) stays the editor's decision, because that
is where the editor draws its rows.

**One collector, in one place.** `TaskDetailEventHost` is the only place in
the screen path that collects `coordinator.events`. It hands the events to the
pill, the snackbar and the notification channel. A second collector cannot be
added without removing this one. The invariant is not new — it is the one
`2026-10-22-an-event-bus-has-one-consumer.md` established for the screen as it
stood. What is new is that the collector has a name and a home: the
decomposition could have moved it into the screen body and back without
anything noticing, and now it cannot be moved without being seen.

**The saveable flags stay at the root.** `showAiSheet` and `showTimeEntrySheet`
are owned by `TaskDetailContent` and not by the loaded branch: a sheet that is
open while the state leaves `Loaded` must come back when it returns, and a flag
owned by the branch would be gone by then. `rememberDialogState` and the two
flags are the screen's saveable boundary and did not move.

**The undo offers are built in one place.** Every undo is the same shape — a
title, the word "Undo" and what the undo does — so `toUndoNotification` builds
the offer and the screen only carries it to the notification host. The strings
are unchanged, and the `onDeclined` of the archive and series offers still
navigates back *after* the offer is made.

**The editor's state has one owner.** `TaskDetailEditorState` is the only state
the editor holds: the attachments, the optional properties and the relations
are computed by the composable that builds it, and the sections file reads that
one class. A review of the split found an intermediate holder between the two —
a class whose fields were copied one by one into the state it fed, so the same
facts had two owners and one lifecycle — and it was removed. What replaced it
is not a new layer: the picker is a function that returns the launcher, and the
toggle is a function that returns the next set.

**The callback bundle is assembled in groups.** `TaskEditorCallbacks` has 28
fields, and detekt's `LongParameterList` exempts data classes but not the
functions that fill them: a function that takes them all would need 28
parameters, and a function that constructs them in one expression would be one
long expression again. The bundle is therefore built in three groups —
the schedule rows, the value rows and the screen rows — each of them a `copy()`
on the bundle, so every function stays inside the eight-parameter rule.

## Rationale

The alternative was to keep one file and split the composable into private
helpers inside it. It was rejected for one reason: the file was still 1,278
lines, and the reader of the screen would still have to hold the whole thing in
their head to answer a question about the undo toast. The suppression would
have been gone, and the problem would not have been.

The alternative to the three-group callback assembly was a second parameter
object between the screen and `TaskEditorCallbacks`. It would have added a type
that exists only to satisfy a lint rule, and the rule is satisfied already.

## Consequences

- `TaskDetailContent()` reads as a composition root: it collects the state,
  owns the screen's flags and delegates the rest.
- The `LongMethod` and `CyclomaticComplexMethod` suppressions are gone, and the
  complexity was decomposed rather than re-suppressed. The `FunctionSignature`
  suppression is gone too — the rule was already satisfied.
- The undo toast keeps its one path to the screen: this change did not repair
  that flow, it kept the collector that the earlier fix established and gave it
  an owner. The notifications the screen routes are the same ones as before.
- The behaviour, the public parameters, the test tags, the accessibility
  behaviour, the localisation and the layout are unchanged.
- `TaskDetailEditorState` and `TaskDetailRelations` are `internal` because the
  sections file reads them; everything else stays private.
- The editor is still the largest of the four files, and it was not split
  further for the sake of the line count. Its parts that have no owner of their
  own — the attachment observation, the optional-property visibility, the
  notification permission, the internal-link search — stay with the thing they
  serve, and a new state-holder layer for them would have been a layer without a
  second consumer.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/screen/TaskDetailContent.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/screen/TaskDetailEditor.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/screen/TaskDetailSections.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/screen/TaskDetailOffers.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/components/detail/TaskEditorCallbacks.kt`
- `docs/decisions/2026-10-22-an-event-bus-has-one-consumer.md` — the invariant this
  change keeps and names: the screen collects `coordinator.events` once
- commit `8db61c602f` — "the task detail collects its events once", the fix that
  was already in the base of this work
- issue [#3277](https://github.com/gazon1/sing/issues/3277)
