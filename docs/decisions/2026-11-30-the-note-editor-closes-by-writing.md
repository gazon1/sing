---
title: "The note editor closes by writing"
date: 2026-11-30
status: accepted
tags: [notes, draft, navigation, back, persistence]
issue: "#2724"
---

# The note editor closes by writing

## Context

The note editor autosaves *into the note itself*: the draft is the note, and a
keystroke is written to the same row the editor is editing. There is no separate
draft store behind it — the note's title and body columns are the draft.

Leaving the editor was nevertheless a discard. `NoteEditorScreen` asked
"Discard changes?" whenever the draft was dirty, and `NoteEditor.closeEditor()`
called `discard()`, which reverted the draft to the last checkpoint and left the
repository alone.

Two things went wrong with that, and they compounded:

1. The question was asked about text that was about to be written anyway. The
   editor autosaves; the only thing the question protected was the *window*
   between the last keystroke and the debounce.
2. The discard did not merely skip a write — it armed one. The pending
   autosave still held the *old* draft, and it landed after the discard: the
   repository got the old body over the new one, and the note came back with
   the text the user had replaced. Closing the editor inside the debounce
   window therefore *lost* the body instead of keeping it (#2724).

The issue offered two ways out: the screen flushes the draft before it
navigates, or `closeEditor()` stops discarding and lets the last autosave land.
The second one has a trap the first one shares: the editor is closed by a pop,
and the pop destroys the ViewModel — so a write that rides on the ViewModel's
own scope is cancelled by the very gesture that asked for it.

## Idea

The note editor's editor *is* the note. There is nothing to discard that is not
also the note's content, so a discard question in front of the back press is
the wrong shape: it asks the user to decide about a write the editor is going
to make anyway.

The task detail already had the right shape for "the screen's content outlives
the screen's lifetime": the write rides on `PersistenceScope` — an
application-lifetime scope — because the pop destroys the screen the draft
belonged to (ADR `2026-11-28`).

## Decision

**Closing the note editor writes what is on screen. The discard question is
gone from this screen.**

- `NoteEditor.closeEditor()` no longer calls `discard()`. It stops the rewrite
  watcher and writes the draft.
- The write runs on `PersistenceScope`, the application-lifetime scope the task
  detail's flush uses. `PersistenceScope` is a **required** constructor
  parameter of `NoteEditor`: a default would build a scope here that nothing
  owns and nobody cancels, and the ownership of that scope would be invisible
  at every other place that constructs an editor.
- The write is the same writer the autosave uses, under the same lock. The
  base class gained one `protected` seam for it — `writeNow()` — which takes
  `writeLock` and reads the draft *inside* the lock: a write already in flight
  may have changed what the draft says (the note this editor created now
  exists), and a write built from the copy taken before the lock would create
  that note a second time.
- `NoteEditorScreen` dispatches `Close` and pops. There is no dialog, no
  `isDirty` check in the screen, and no `DiscardChangesDialog` on this screen.
  The task create editor and the project editor keep theirs: their drafts are
  *not* the entity, so there is something there to throw away.

## Rationale

The screen cannot flush and then pop without the same scope problem the task
detail had, so both options in the issue end at the same place: the write has
to outlive the ViewModel. Once that is settled, the question is what the write
*is*. Writing it makes the editor's contract honest — the text on screen is the
note — and it removes the failure mode entirely rather than narrowing its
window.

The alternative — keeping the question and flushing on "Discard" as well —
keeps a dialog in front of a gesture whose answer is already implied, and it
keeps a second path (the dialog's "Discard") that does something different from
the gesture (leave without writing). Two ways to leave, one of which loses
text, is the shape the bug had.

## Consequences

- The note editor never drops a body again: a keystroke inside the debounce
  window is written by the close, on a scope the pop cannot cancel.
- `NoteEditor` requires a `PersistenceScope`; `NotesDiModule` supplies it.
- `DraftMviViewModel` gains exactly one member, `writeNow()` — `protected`, and
  documented as "the write a navigation owes". The mutation path stays final. The
  class now carries 17 functions, one over detekt's per-class limit, so it
  suppresses `TooManyFunctions` the way the other big view models do.
- A closing write that fails is logged, not shown: the screen is already gone.
  The text stays in the editor's draft, which the autosave will try again.
- The note editor's back press is still answered by the screen's own
  `ImeAwareBackHandler`, so it is still not predictive (the remaining screens
  are tracked by #3301).
- `NoteEditorTest.closeEditor clears state without saving` is replaced by
  `closing the editor inside the autosave debounce writes the typed body`,
  which asserts the repository holds the typed body after the editor's scope
  has been cancelled the way the pop cancels it.
- The desktop flow test that covered the discard dialog
  (`NoteEditorDiscardGuardFlowTest`) is now
  `NoteEditorBackPersistsFlowTest`: it asserts that a back press writes the
  body and that nothing is asked.
- `Maestro/flows/notes/01-edit-body.yaml` leaves the editor with the back
  button instead of the save button — the path the bug lived on — and waits for
  the note's snippet to appear before it kills the process.

## Links

- Issue [#2724](https://github.com/gazon1/sing/issues/2724).
- ADR `2026-11-28-the-back-swipe-is-the-navigation-s-pop.md` — `PersistenceScope`
  and why a navigation-owed write cannot ride on the screen's scope.
- ADR `2026-11-28-draft-mvi-stays-app-owned.md` — the draft protocol stays
  app-owned. Its inventory line "`closeEditor` reverts to the last checkpoint"
  described the note editor's contract at the time; it does not hold any more, and
  this entry is why.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/DraftMviViewModel.kt`
  — `writeNow()`.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/presentation/viewmodel/NoteEditor.kt`
  — `closeEditor()` and `flushPendingEdits()`.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/presentation/screen/NoteEditorScreen.kt`
  — the back press.
