---
title: "The bridged text field flushes on demand"
date: 2026-12-01
status: accepted
tags: [text-field, bridge, flush, draft, persistence, navigation]
issue: "#3328"
---

# The bridged text field flushes on demand

## Context

The bridge pushes a bridged field's text upstream asynchronously — the push is
observed, so it lands a beat after the keystroke. A screen that writes what the
field holds therefore has to ask for the push to happen *now*, or it writes the
text from before the last keystroke.

The note editor was the first to ask, through a `TextFieldFlush` handle the screen
held and called before its write; the decision behind that
(`2026-11-30-the-note-editor-closes-by-writing.md`) left generalizing the flush to
the other editors that bridge a text field as a follow-up — [#3328].

The task create editor, the chat, the external agent, the project editor, the
calendar sync save, the saved agenda save and the attachment annotation were the
same shape without the ask: their save, send or submit wrote the text from before
the last keystroke, and a keystroke inside the debounce window was dropped.

## Decision

**The flush belongs to the bridge, not to the editor that happened to need it.**

- The bridge exposes it through its overloads: the one for an [OwnedText] source
  takes the handle as a required parameter (the screen writes what the field
  holds); the one for a [StaticText] source takes it as optional (the screens
  that write ask for it, the rest do not).
- The handle is the screen's to hold. The screen that writes — saves, sends,
  submits, closes that write — keeps the handle and calls `flush()` before the
  write.
- The flush is guarded by **who is ahead**. A field that holds what the upstream does
  not is ahead: its text is the pending edit, and the flush sends it. A field that
  holds less than the upstream is behind: the upstream replaced the value and the
  field has not taken it yet, and pushing what the field holds would undo the
  replacement — a cleared draft comes back. An **owned** source declares the
  replacement with its count of replacements; a **static** source has no count, so
  the bridge recognises the replacement from the upstream's own movement: a value
  the upstream holds that it did not hold before, and that the field never pushed,
  is one the upstream wrote itself.

## Consequences

- A keystroke inside the debounce window is written by the screen's flush before
  the write, and the write carries what is on screen.
- Editors that do not write what the field holds never ask and never hold a
  handle.
- `TextFieldStateBridgeUiTest` pins that the flush pushes what the field holds —
  on an owned source and on a static one.
- A static upstream that is replaced from the outside is recognised by its own
  value, so a flush in the window before the field has taken the replacement
  declines instead of pushing the field's stale text back. The window is the
  reason the recognition lives in the bridge: the upstream→field pull is an
  effect, and a screen's write can land before it runs. `a_flush_does_not_push_a_cleared_static_upstream`
  pins it.
- The recognition cannot tell an upstream that replaced the value with a text the
  field pushed *earlier* from an upstream that lags behind. The lagging case wins,
  the same trade-off the owned source solves with its count.

## Links

- Issue [#3328](https://github.com/gazon1/sing/issues/3328) — this decision.
- ADR `2026-11-30-the-note-editor-closes-by-writing.md` — the note editor's flush;
  the follow-up generalized it.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/textfields/TextFieldStateBridge.kt`
  — the handle and the overloads that fill it in.
