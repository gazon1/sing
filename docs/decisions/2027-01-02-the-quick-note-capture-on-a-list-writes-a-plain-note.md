---
title: "The quick capture of a note on a list writes a plain note, and the note is opened where it was written"
date: 2027-01-02
status: accepted
tags: ["notes", "ux", "quick-add", "navigation"]
---

# The quick capture of a note on a list writes a plain note, and the note is opened where it was written

## Context

The application had exactly one way to write a note without opening the editor
first: the quick-add row on the notes list. Every other list in the
application - the task lists (Today, Inbox, Upcoming, and the project and tag
drill-downs), the project list, the tag list - offered no way to capture a
thought at all. A person who had a sentence in their head while looking at
their tasks had to leave the list, find the notes list, type it there, and come
back.

The notes list's row was also private to that screen: it was a composable
inside `NotesListScreen.kt`, so nothing else could draw it and nothing else
could reuse what it did.

Two things had to be decided, and each of them had more than one reasonable
answer:

- **What does a capture on a list write?** A note attached to the thing the
  list is about - the task, the project - or a note that belongs to nothing in
  particular yet?
- **Where does the new note open?** In the editor, over the list the
  person is looking at, or in the notes list somewhere else?

## Idea

- One row captures a note's title, and the row is one component that any
  surface can draw.
- The capture writes a *plain* note: one that belongs to no task and to no
  project yet.
- The note opens right where it was written, so the person keeps their place.

## Decision

**The capture is one component, in two layers.** `NoteQuickAddRow`
(`feature/notes/components/NoteQuickAddRow.kt`) is the field and nothing else:
it holds the typed words and hands the trimmed, non-blank text to its caller.
It is the notes list's own quick-add row, extracted as it was - same field,
same leading `+`, same `ImeAction.Done` submission, same emptying of the field
and the same `clearFocus()` after a submission.

`QuickNoteCaptureRow` (`feature/notes/components/QuickNoteCaptureRow.kt`) is
the capture that writes: it takes a `NotesRepository`, creates the note, and
hands the new id to its caller through `onCreated`. A failed write is *said* -
the row shows the message instead of swallowing the failure, because a capture
that silently does nothing reads as a capture that worked and lost the note.

**The capture writes a plain note.** `NotesRepository.createNoteWithTitle`
creates a note with a title and no owner, and the capture uses it as it is.
The note is *not* attached to the task or the project the list is showing, and
this is not an omission: a list has no single subject. A project list shows
many projects, a tag list shows many tags, and the agenda list shows the
person's tasks rather than one of them. Attaching the note to whichever item
the person happened to be looking at would make the note's owner depend on the
scroll position of the list. The note is attached to what it is about later,
by the person who wrote it, in the editor the capture opens.

**The note opens where it was written.** The capture navigates to
`AppDestination.NotesGraph(AppDestination.NotesStartRoute.Preview(id))` when
the note is created. The preview is the existing start route of the notes
graph, so no navigation model changed; the preview screen carries the Edit
action that opens the editor.

**The wiring belongs to the notes feature.** `QuickNoteCapture`
(`feature/notes/components/QuickNoteCapture.kt`) is the capture as the app
wires it: the repository comes from the graph and the note opens on the
preview. A surface that is not the notes list draws that one composable and
says nothing else about notes — where the note is written and where it opens
are the notes feature's business.

**The three surfaces that carry the capture** are the agenda screen - which is
the task lists, including the project and tag drill-downs - the project list
and the tag list. The agenda draws it through a `quickCapture` slot on
`AgendaContent`, so the content stays content and the screen decides what the
slot holds. The tag list takes the same slot: `TagsScreen` is drawn by tests
and by a debug host that have no graph at all, so the screen does not resolve
the repository itself - `TagsSettingsEntry`, the tags feature's entry point,
fills the slot.

**The caret stays where the submission left it.** The row's `clearFocus()`
after a submission is the decided behaviour of the notes quick-add row (see
the focus policy ADR). The question of keeping the caret in the field after a
submission is a separate, open policy change (#2017) and was deliberately not
changed here.

## Rationale

- **A note cannot belong to a tag.** The note's owner columns are
  `task_id` and `project_id`; there is no tag on a note. A capture on the tag
  list therefore has no owner it could give, which is one more reason the
  capture writes a plain note.
- **A list has no single subject.** Attaching to the visible item would make
  the note's owner a function of where the list was scrolled to. A note the
  person attaches on purpose is worth more than a note attached by accident.
- **One capture, many surfaces.** The field's behaviour - what submits, what a
  blank row does, what happens to the focus - is decided once and is the same
  everywhere. The notes list keeps its own behaviour because the extraction
  did not change it.
- **The note opens where the person is.** Navigating away to the notes list
  would lose the place the capture was made in; the preview keeps the place
  and still gives the editor one tap away.
- **A failure that is not said is a lost note.** The capture is the one place
  where words are typed and then handed to a write that can fail. Swallowing
  that failure would leave the person believing the note was saved.

## Consequences

- The task lists, the project list and the tag list each carry a one-line note
  field under their top bar. The agenda's capture is drawn only in the
  non-selection branch: a selection bar is about acting on the selected
  tasks, and a field there would be a field inside a mode.
- The notes list's quick-add row is now `NoteQuickAddRow`, and the notes list's
  behaviour is unchanged.
- The capture creates a note through the repository from a composable. The
  repository is injected with `koinInject()`, as repositories are elsewhere in
  screens; no ViewModel was added for a row that writes once and navigates.
- The tag list draws the capture through a slot, and the agenda draws it
  through a slot: a screen that is drawn without a graph - by a test, by a
  debug host - must not resolve a repository to draw a field it does not own.
- A note captured from a list is a plain note. The attachment of it to a task
  or a project is a step the person takes afterwards, in the editor.
- The focus policy ADR's inventory now names
  `feature/notes/components/NoteQuickAddRow.kt` as the file that holds the
  quick-add row's single `clearFocus()`.

## Links

- `docs/decisions/2026-09-09-notes-quick-add.md` - the quick-add row on the
  notes list, and the extraction's origin
- `docs/decisions/2026-12-24-desktop-primary-input-focus-policy.md` - the
  focus policy the capture's `clearFocus()` sits inside
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/components/NoteQuickAddRow.kt` -
  the field
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/components/QuickNoteCaptureRow.kt` -
  the capture
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/components/QuickNoteCapture.kt` -
  the capture with the app's wiring
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/domain/port/NotesRepository.kt` -
  `createNoteWithTitle`, the write the capture makes
