---
title: "A note preview fetches its link preview from the ViewModel"
date: 2026-12-01
status: accepted
tags: [notes, link-preview, mvi, viewmodel]
---

# A note preview fetches its link preview from the ViewModel

## Context

The shared link-preview machinery came in as three pieces (#3218–#3220): a repository
that owns the cache and the guarded fetch, a **slot** that turns "the address this
text names" into "the card to show", and the card itself.

The task detail screen uses the slot like this: the screen holds the address it
wants shown, and a `LaunchedEffect(url)` calls `slot.refresh(url)` when the address
changes. The screen therefore starts a network request from a composable.

A note body is different from a task title: the address is *inside* the body, and
the body changes while the screen is open — the user edits the note, or the note is
reloaded. The question "which address does this note name?" is a question about the
note, and the note is the ViewModel's.

## Idea

Let the ViewModel answer that question and start the fetch, and let the composable
draw what it is given.

## Decision

**The ViewModel owns the address and the fetch; the composable only draws and can
hide.**

- `NotePreview` holds a `LinkPreviewSlot` whose `urls` flow is the note's own body
  (the first external address in it), and calls `slot.refresh(url)` when the note is
  loaded or reloaded.
- `NotePreviewScreen` collects `viewModel.linkPreview` and renders the shared
  `LinkPreview` under the note body. It starts no request of its own.
- The dismissal is an intent (`NotePreviewIntent.HideLinkPreview`) like every other
  user action on that screen.

## Rationale

The composable-triggered pattern works for a task because the address is a field the
screen already holds. A note's address is derived — it is the first external link in
a rich-text body — and deriving it in the composable would mean parsing HTML during
composition, on every recomposition, and re-parsing it to decide whether to fetch.

The ViewModel already watches the note: it reloads it, and it knows the body is now.
One owner for "what the body names" and for "the page for it" means the two cannot
drift, and a stale answer is dropped by the slot's existing guard — the slot compares
the answer's address with the address the ViewModel names *now*.

It also keeps the lifecycle out of the composable, which is the rule the MVI runtime
is built on: the screen renders state, and every user action is an intent.

## Consequences

- **The two surfaces that show a preview drive it differently.** A task refreshes
  from a `LaunchedEffect`; a note refreshes from its ViewModel. The shared part —
  the slot — is the same in both, and it is the part that owns the cache, the fetch
  and the late-answer guard.
- **`NotePreview` takes an optional `LinkPreviewRepository`.** A test that has no
  business reading the network builds none, and the screen then shows no card.
- **The card is only placed when the state is not `None`.** The shared `LinkPreview`
  resolves the cache through Koin, which a `@Preview` wrapper has no context for.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/presentation/viewmodel/NotePreview.kt`
  — the owner of the address and the fetch.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/linkpreview/LinkPreviewSlot.kt`
  — the shared slot both surfaces use.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskLinkPreviewSlot.kt`
  — the task side, for contrast.
- gazon1/sing#3221 — extracting the first external address from a note body.
- gazon1/sing#3222 — showing that address's preview on the note preview screen.
