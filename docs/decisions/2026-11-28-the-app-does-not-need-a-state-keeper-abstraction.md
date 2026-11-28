---
title: "The app does not need a state-keeper abstraction"
date: 2026-11-28
status: accepted
tags: [saved-state, state, mvi, rotation, desktop]
issue: 3273
---

## Context

Issue #3273 asked whether the app needs a `StateKeeper` — a framework-neutral
contract for state that has to survive a boundary — and, if so, what its smallest
form would be.

The question arrives with a real inventory behind it. The app keeps 107 plain
`remember { … }` sites in `feature/` production code and 30 `rememberSaveable`
occurrences; it uses `SavedStateHandle` in 0 places and `SavedStateRegistry` in 0
places. The MVI library boundary ADR (`2026-11-27-mvi-library-module-boundary.md`)
already ruled out Essenty's `InstanceKeeper` — retention is entry-scoped by the
Nav3 `ViewModelStore` — and left state restoration to this issue. So the question
is real: the app has a lot of remembered state and no contract for what has to
survive what.

The full inventory is in `docs/architecture/state-restoration.md`. In short: the
app has three working mechanisms — Compose's `rememberSaveable` (and Compose's own
`TextFieldState.Saver`), Nav3's saved state (`navSavedStateConfig()`,
`navKeySaver`), and the `DraftStore` (DataStore) plus Room for anything durable —
and two boundaries they do not cross: the editor sheets close on a rotation, and
on the desktop nothing restores a saveable value, because the window's registry is
in-memory and the app drives no save-and-restore cycle.

The draft path is separate and stays separate: `DraftMviViewModel` owns
restore-then-autosave, the 500 ms debounce, the checkpoint, and the discard
semantics. That is durable editor persistence, not UI state restoration, and the
issue explicitly keeps the two apart.

## Idea

1. **Adopt a small app-level adapter.** One holder in `:shared` that wraps
   `rememberSaveable` on Android and `SavedStateHandle` in common code, so a
   screen says "keep this" instead of choosing a mechanism.
2. **Adopt a framework-neutral `StateKeeper` contract.** A new module with a
   lifecycle-agnostic API and explicit rules for serialization responsibility, key
   scope and uniqueness, consume-once, unregister semantics, save timing, and
   unsupported values.
3. **Keep the existing mechanisms and fix the two real gaps where the state
   lives.** Each screen owns its own restoration, and the app grows no new
   abstraction.

## Decision

**Option 3. Do not adopt a state-keeper abstraction.**

The app keeps the three mechanisms it has. The two demonstrated gaps are fixed in
the screens that own the state — the editor sheets get a saver, the desktop
boundary gets documented rather than papered over — and no `:mvi-statekeeper`
module is created.

Concretely:

- **Navigation** stays with Nav3's saved state, and the `SaveableStateHolder`
  decorator stays last in the decorator list (`Nav3State.kt:171-181`), because
  that is what gives each entry its own saved-state scope.
- **Transient screen UI** stays with `rememberSaveable` in the screen that owns
  it. `DialogState` and `OverlayState` are the place to fix the sheet gap: they
  are the two shared holders that 28 call sites use, so one saver there closes
  the gap once instead of 28 times.
- **Editor drafts** stay with `DraftStore` and `DraftMviViewModel`. No part of
  that lifecycle moves into a generic contract.
- **Domain data** stays in Room and DataStore.
- **ViewModel-owned screen state** (the search query, the agenda selection, the
  notes filter) is not restored after process death. That is a per-screen
  product decision, not a framework gap: `SavedStateHandle` is already on the
  common classpath, and the Nav3 decorators that could feed it are applied, so
  the integration path is open — a screen that wants it takes the handle and
  uses it. Nothing restores such state today.

## Rationale

- **No consumer has been demonstrated.** A contract is justified by a caller who
  cannot be served by what exists. Every screen in this app can already write
  `rememberSaveable`, hold its state in its ViewModel, or persist it. The
  inventory found no screen that needed a third way.
- **The existing mechanisms already cross every boundary the app promises.**
  The two Maestro flows that state the promises — a rotation keeps the editor
  usable, a process kill keeps the data — pass today, and the mechanisms that
  make them pass are the ones already in the tree.
- **A generic contract would have to reproduce the draft lifecycle to be worth
  anything.** The only state in the app that genuinely has to outlive a process
  is the editor draft, and that already has a mechanism with a restore, a
  debounce, a checkpoint and a discard. A keeper contract that did not
  reproduce it would be a worse way to do the same thing.
- **A second retention authority is a cost, not a convenience.** The app already
  has three owners of retention — Compose, Nav3, the draft store. A fourth
  would need its own rules for key scope, consume-once and unregister, and every
  one of those rules is a place where state can be lost quietly. The issue
  itself asks for those rules to be specified; specifying them well is most of
  the cost of the abstraction, and the inventory says the abstraction is not
  needed.
- **The desktop is the honest test of such a contract.** Three facts, kept apart:
  the desktop *provides* a saved-state registry, that registry *saves* into memory,
  and nothing *persists* it — the app drives no save-and-restore cycle, so a
  saveable value does not outlive the composition it was created in, and nothing
  survives a restart except what was persisted. A framework-neutral contract would
  have to answer "what does this mean on a platform whose registry dies with the
  process?" — and the honest answer is "nothing is restored", which is what the
  existing mechanisms already say.
- **Option 1 is the same thing under another name.** An app-level adapter over
  `rememberSaveable` is `rememberSaveable` with an import. It would be adopted
  for consistency, and consistency is not a reason to add a layer.

## Consequences

- **No new module, no new API, no new dependency.** The MVI library stays a
  runtime over coroutines and a ViewModel; the app keeps Android + JVM Desktop
  as its targets.
- **One gap is tracked, not fixed here.** The editor sheets losing their open
  state on a rotation is recorded in `docs/architecture/state-restoration.md`
  with a reproducer and a follow-up issue. The desktop boundary is documented
  rather than fixed: it is a property of the platform, and the app's own
  promise there — the data and the drafts survive a restart — already holds.
- **The state inventory is now written down.** A screen that needs a new
  restoration boundary has a table to add a row to, instead of a pattern to
  invent.
- **A screen that wants process-death restoration of ViewModel-owned state now
  has a documented path**: `SavedStateHandle` in common code, fed by the Nav3
  decorators the app already applies. The dependency and the decorators are in
  place; what is *not* in place is any ViewModel that uses the handle. That is a
  per-screen change, made in the screen, and it does not need an ADR each time.
- **The door is not closed.** If a screen appears that needs to survive a
  boundary none of the three mechanisms crosses, this decision is the thing to
  reopen — with that screen as the consumer in hand.

## Links

- Issue: https://github.com/gazon1/sing/issues/3273
- Follow-up: https://github.com/gazon1/sing/issues/3294
- Inventory: `docs/architecture/state-restoration.md`
- MVI boundary: `docs/decisions/2026-11-27-mvi-library-module-boundary.md`
- MVI boundary doc: `docs/architecture/mvi-library-boundary.md`
- Draft lifecycle: `docs/decisions/2026-11-26-the-draft-keeps-one-value-and-one-snapshot.md`
- Route survives the rotation: `docs/decisions/2026-11-25-the-selected-tab-survives-the-configuration-change.md`
- Saved state contract: `docs/decisions/2026-09-29-saved-state-config-must-be-per-graph.md`
- Desktop nav stack is in-memory: `docs/decisions/2026-09-16-nav3-desktop-in-memory-no-savedstate.md`
  (that ADR's premise — "the desktop registry is always null" — is corrected in it;
  the decision it took still stands)
