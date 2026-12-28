# Design — Desktop app commands and the command palette

## What this change reaches across

Three layers: a shared model (`core/commands`), the screens that publish into
it, and the Desktop shell that reads it. The reason it is one change is that
the layers are useless apart — a model with no publisher is a library, and a
publisher with no reader is dead code.

The decision that shapes all three is in
`docs/decisions/2026-12-27-the-command-model-is-one-thing-with-many-adapters.md`:
the model is small, it holds no state, and availability is a question asked at
the moment of execution. This document does not repeat that reasoning; it says
what follows from it.

## The seams

| Seam | What crosses it | What does not |
|---|---|---|
| screen → scope | a list of commands, published on every recomposition | the screen state, the task, the sheet |
| scope → dispatcher | a list of commands, read when a command is asked for | anything about which screen is on top |
| dispatcher → command | one call, after the availability was asked again | the command own business |
| adapter → dispatcher | the key of the command (palette) or the action id the keymap runtime resolved, mapped to a key (keyboard) | the way the command runs |

The scope is the only piece of shared mutable state in the change, and it holds
no state of its own: it holds the actions the screens published, and the
actions belong to the screens. A screen that leaves the composition takes its
commands down, and the screen underneath takes over — which is why the scope
keeps a stack rather than a single list.

## Where the key is read

Compose gives a key event to the *focus chain*: to the node that holds the
focus and to its ancestors, from the root down. With nothing focused there is
no chain, and no `onPreviewKeyEvent` in the tree is ever asked — which is
exactly the state a Desktop window is in between a click on a list row and a
Tab. The click moved the pointer, not the focus, and "complete *this* task" is
asked by exactly that person.

So the shortcut is read at the **window**, which sees every key, and the window
hands it to the shell over a seam that holds a handler and nothing else
(`DesktopShortcutDispatch`). The shell installs its handler on every
recomposition, because the handler reads the state of the moment: whether the
palette is open, and whether a text field owns the keyboard. A handler
installed once would answer with the state it was built with.

The seam carries no state, no screen and no task. `Ctrl+Q` is not a command of
the app: the keymap resolves it in the scope of the window — the scope that is
in force in every context — and the shell answers it by leaving the app. It is
deliberately not a command — it has no id and no palette row.

## The keyboard belongs to the keymap runtime

The seam does not decide *which* chord was pressed. That is the job of
`gazon1/keymap-runtime`: the strokes, the chords, the sequences, the scopes
and the priority between them are the library's, and the app publishes it a
configuration at a time. The adapter between them is one line wide: a resolved
action is an action id of the runtime, and the desktop adapter maps that id to
the *key* of a command — the key goes to the dispatcher. The runtime's own
token is not the app's word for the command, and it is never derived from the
name of the command.

The scopes of the app are the states of the app as far as the keyboard is
concerned, and they are a chain: `app` (the window), `app.any` (the chords
that stay available in every context), `app.idle` (the chords of the app) and
`app.screen` (the chords of the screen on top). The path of the scopes that
are active is what says which chords are on offer — the palette being open
leaves the path at `app`, a field that owns the keyboard leaves it at
`app.any`. The rule "the shortcuts stand down while the person is typing" is
therefore a scope path, not a special case in a matcher, and the palette's own
chord is the one that lives above the typing context.

The chords are written down once, in `DesktopKeymapBindings`, in the notation
of the library. The window menu, the palette's shortcut column and the
resolver read that one table, so they cannot disagree about which key does
what.

The library lives in `jvmMain` only: `commonMain` — and with it the command
model and Android — does not see it.

## The typed command model

A command is three things that belong together: the key (`CommandKey<P>` —
the identity and the type of the payload), the description (`AppCommand<P>`)
and the offer (`CommandAction<P>` — the description, the availability and
the handler). The key is the identity at runtime as well: two keys with the
same name are two commands.

The registry of many payload types needs an erasure, and the erasure stays
inside the dispatcher: the typed path finds the action by the key itself and
hands the payload back to the handler in the one place where the key says what
the payload is.

The palette consumes a projection — `CommandEntry` — that carries the
identity, the title, the keywords and the availability, and no payload and no
handler. It names a command; the dispatcher runs it.

The Desktop test harness is the window in a test: it holds the seam and asks
it before the Compose tree, the way a real window asks its preview handler
before the tree.

## The focus lifecycle

The palette is the only piece of the change that moves the focus around, and it
does so through the two foundations that already exist:

- the primary-input policy (`RequestPrimaryInputFocus`) — the palette asks for
  the focus of its search field with it, and asks once, when the palette
  appears;
- the focus traversal (`tabMovesFocus`, and the own traversal of Compose) — the
  palette is an overlay outside the traversal of the screen underneath, and it
  takes the arrows and the Escape key for itself while it is open.

The focus the palette takes is given back through the registry the shell owns:
the control that had the focus when the palette opened is remembered, and it is
given the focus back when the palette closes — unless the command that ran
navigated away, in which case the destination policy decides, or unless the
command took the focus for itself, in which case the palette hands nothing
back. When the remembered control is gone, the fallback is the shell's own
menu button: it is on every screen, in the same place, and always focusable.

## Why the palette is a sibling of the drawer

The shell draws the drawer, the scaffold and the palette. The palette is a
sibling of the drawer rather than a child of the scaffold, so the keys it
handles cannot reach the shell own key handler — the two never see the same
key event, and neither has to know about the other keys.

## Rollback risk

Low. The model is additive and the adapters are Desktop-only: deleting the
Desktop adapter and the publishers leaves the app as it was. The one thing
worth naming is the shared `commonMain` model — it is new code with no Android
readers, so a rollback that kept it would leave an unused package, which the
unwired-surface detector reports.

## The alternative that was not taken

A third-party fuzzy matcher was considered and rejected: the search rules are
four lines long, and a fuzzy matcher is a dependency to keep up to date for a
job that fits in a screenful of code and a unit test.

A key-handling library was rejected at first and then adopted: the app's own
matcher was a smaller version of `keymap-runtime`, and the smaller version
is where the sequences, the contexts and the timeouts would have been found
twice. The library is a dependency now — pinned, declared in one place, and
confined to the Desktop layer.
