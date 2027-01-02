---
title: 'The share port reports an outcome, and the desktop shares by copying'
date: 2026-12-27
status: accepted
tags: ['share', 'platform', 'contract']
issue: '#4087'
---

# The share port reports an outcome, and the desktop shares by copying

## Context

The `SharePort` had two implementations and no honest answer.

On Android it opened `ACTION_SEND` behind a system chooser, which is a real share
sheet. On the desktop it did two things: it copied the text to the clipboard, and
then it opened a `mailto:` composer through `Desktop.browse`. It checked whether the
`MAIL` capability was supported — the wrong capability, since `mailto:` is not a
share — and it swallowed every failure. The method answered `Boolean`, and the answer
was `true` for both a share that had been handed over and a clipboard copy that had
been made, so a caller had nothing to tell the user with.

The desktop's callback was worse: it passed the task row's title as *both* the
subject and the body. The row is a projection — a title and little else — so the
description never left the device, and the action looked like it worked.

On Android the task context sheet had no Share row at all, so the one platform with
a real share sheet did not offer one.

## Idea

Two changes, and they are the same change seen from two sides:

- the port must be able to say *what happened*, in words the screen can show;
- the text that is shared must be the entity's own text, not a row's.

## Decision

`SharePort.shareText` returns a `ShareOutcome`:

| Outcome | What it means |
|---|---|
| `Shared` | the platform's share sheet took the text |
| `CopiedToClipboard` | there was no share sheet, so the text went to the clipboard |
| `Unsupported` | the platform has no way to share the text at all |
| `Failed(reason)` | the platform refused, and the reason is in words the user can be shown |

**The desktop shares by copying.** The clipboard is what the desktop has; there is no
system share sheet to open. The outcome says `CopiedToClipboard`, so the user is
told the text is on the clipboard rather than being shown a share that never
happened. The `mailto:` composer is gone: opening a mail window is not a share, and
it is not what the user asked for.

**The Android port opens the system chooser** with `ACTION_SEND`, `text/plain`,
`EXTRA_TEXT` and `EXTRA_SUBJECT`. The chooser is mandatory rather than an
optimisation — `startActivity` on a bare `ACTION_SEND` resolves against whichever
app the system picks, which varies by OEM.

**The shared text is built from the entity.** `TaskShareText` and `NoteShareText` are
pure functions over the task and the note: the title, and the description or body
under it when there is one. The list row is never the source.

**The share is dispatched to the ViewModel, not to the port from the Composable.**
The agenda dispatches `AgendaIntent.TaskShareClicked`; the ViewModel reads the task,
builds the text, calls the port and reports what came back as
`AgendaUiEvent.ShareFinished`. The screen shows the outcome in a snackbar. The notes
list does the same with `NotesIntent.Share` and `NotesUiEvent.ShareFinished`.

**The words are honest about what the app knows.** The app knows the operating
system took the text. It does not know that any receiving app ever delivered it, so
the message says *Shared* and not *Sent successfully*.

## Rationale

A `Boolean` cannot carry *the share sheet opened* and *the text was copied*, and the
two are different things to the person who asked. A port that answers a question it
cannot answer is a port whose caller has to guess — and the guess was wrong in the
direction that hides the problem: the action looked like it had worked.

`mailto:` was not a share in any sense the word has here. It opened a mail composer
on a machine that has no notion of a share sheet, which is a mail window the user
never asked for, and it was checked with `Desktop.Action.MAIL`, which says nothing
about whether a share is possible. Removing it is not a limitation being accepted;
it is a lie being stopped.

Building the payload from the entity is what the issue was about. A row is a
projection chosen for the width of a list, and a share built from it silently drops
the text the user wrote — the one thing they asked to send.

The outcome travelling to the screen, rather than a message being composed in the
ViewModel, keeps the words in the screen and the decision in the ViewModel. The
screen knows the language the user is reading; the ViewModel knows the fact.

## Consequences

- Every implementation of the port answers with a truth the caller can show. There is
  no `true` that means two different things.
- A failed share is visible: the user is told what failed, and the reason the
  platform gave.
- The desktop says *copied to the clipboard* rather than claiming a share that
  happened.
- Android's task context sheet has a Share row, and both platforms reach the same
  port through the same ViewModel path — so the two platforms cannot drift apart on
  what is shared.
- The desktop port's clipboard is injected, so the headless case — the one that has
  to be right — is reachable from a test that needs no desktop session.
- `ShareOutcome` is a common type with no Compose and no platform types in it, and
  the Android port's exceptions never reach common UI: they are translated into
  outcomes at the boundary.
- The notes list offers Share for exactly one selected note: with two selected there
  is no single text to hand over, and an action that quietly picked one of them
  would be a lie about what was shared.
- The settings export share reports its outcome too, rather than dropping it — the
  same rule, applied to the surface that already existed.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/files/ShareOutcome.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/files/SharePort.kt`
- `shared/src/jvmMain/kotlin/com/singularity/todo/core/files/JvmSharePort.kt`
- `shared/src/androidMain/kotlin/com/singularity/todo/core/files/AndroidSharePort.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/logic/TaskShareText.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/domain/logic/NoteShareText.kt`
- Issue #4087
