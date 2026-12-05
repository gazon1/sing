---
title: "The UnsavedChangesGuard is not extracted: the two Back ladders differ in semantics"
date: 2026-12-05
status: accepted
tags: [research, ui, compose, architecture]
issue: "#3376"
---

# The UnsavedChangesGuard is not extracted: the two Back ladders differ in semantics

## Context

[#3376](https://github.com/gazon1/sing/issues/3376) asks for an *evaluation* of a shared
`UnsavedChangesGuard` for Back handling in Task Create and Project Editor: describe the
two flows side by side, decide whether a shared component removes meaningful duplication,
and either migrate both consumers to a minimal shared API or record an explicit
no-extraction decision. The issue names its own escape hatch: "If the two flows are not
sufficiently identical, close the investigation with a no-op decision" (the issue's own
framing, in the thread that opened it).

The premise of the issue — that a shared guard might be extracted — was already scoped
by the predecessor decision
([2026-12-05-the-task-editor-boundary-is-not-reusable-by-project-editor.md](2026-12-05-the-task-editor-boundary-is-not-reusable-by-project-editor.md),
[#3311](https://github.com/gazon1/sing/issues/3311), PR #3374), which named
`core/ui/components/UnsavedChangesGuard.kt` as *the* smallest reusable seam **if**
extraction were justified. This entry answers that conditional. No production code
changed to produce it.

How the two entries relate, so that nobody reads the predecessor as an outstanding
recommendation:

- #3311 identified a *candidate* abstraction from the consumers it knew about at
  the time, and named `core/ui/components/UnsavedChangesGuard.kt` as the smallest
  seam **if** extraction were justified;
- #3376 tested that candidate against Project Editor's actual behavior, and the two
  semantics are incompatible (section 2);
- the candidate is rejected, so the predecessor's *conditional* guard recommendation
  is closed — a reader should not carry it forward as a pending architectural
  recommendation;
- the predecessor is **not** invalidated wholesale: its other finding — the
  `OverlayState` / `DialogState` duplication in `core/ui` — is untouched and remains
  open (see Consequences).

## Idea

1. **Extract** a shared `UnsavedChangesGuard` component into `core/ui/components/` and
   migrate both editors to it.
2. **Extract a variant** — one that keeps the discard side effect out of the component
   (the component owns only the ladder and the dialog).
3. **Do not extract** — keep the two ladders feature-local and record why, so the question
   is not re-opened on the next editor.

## Decision

**Option 3 — no shared `UnsavedChangesGuard`. The two ladders stay feature-local.**

The shared primitives are already shared: `DiscardChangesDialog` and
`ImeAwareBackHandler` both live in `core/ui/components/` and both editors already
import them. What is left over is the *decision ladder* — and the two ladders do not
decide the same thing — plus three copies of a trivial dialog wrapper (section 3). The `saving` arm differs in outcome, and the discard arm differs
in ownership. Any shared component would have to take a feature-specific parameter for
the saving arm (a lambda) and a feature-specific callback for the discard arm — i.e. it
would re-encode the divergence as configuration rather than remove it, and it would sit
in `core/ui` holding a callback that only a feature can implement.

## Rationale

### 1. The two flows, side by side

| Dimension | Task Create (`TaskCreateScreen.kt`) | Project Editor (`ProjectEditorScreen.kt`) | Same? |
|---|---|---|---|
| **Back entry point** | `guardedBack: () -> Unit` (:117) | `guardedBack: () -> Unit` (:88) | shape only |
| **Ladder** | `when { isNavigatingBack -> Unit; state.isSaving -> Unit; state.isDirty -> showDiscard = true; else -> navigator.back() }` (:118-123) | `when { state.saving -> nav.back(); state.isDirty -> showDiscard = true; else -> nav.back() }` (:89-93) | **No** — see section 2 |
| **Re-entrancy guard** | `isNavigatingBack` flag (:89), set before `navigator.back()` on `Saved` (:94) | none | **No** |
| **Dialog wiring** | private `DiscardChangesDialogHost(visible = showDiscard, …)` wrapper (:137, :198) | inline `if (showDiscard) { DiscardChangesDialog(…) }` (:103-111) | same dialog, different plumbing — and a third copy in Saved Agenda (§6) |
| **Discard side effect** | `vm.onIntent(TaskCreateIntent.Discard)` **then** `navigator.back()` (:141-142) — the intent flags the draft as discarded and *schedules* the draft clear under the autosave lock (asynchronous); navigation does not wait for it | `nav.back()` only (:107) — nothing to clear, the project is saved explicitly | **No** |
| **Post-save exit** | `Saved` event → `isNavigatingBack = true` → `navigator.back()` (:93-96) | `ProjectEditorUiEvent.NavigateBack` → `Notification.NavigateBack` → `onNavigateBack = onBack` → **the same `guardedBack`** (:143, :476) | **No** — Project Editor routes its exit *through* the guard |
| **Dirty source** | `state.isDirty` from the draft state | `state.isDirty` from a baseline comparison in `ProjectEditorUiState` | shape only |
| **Shared primitives** | `ImeAwareBackHandler` (:135), `DiscardChangesDialog` | `ImeAwareBackHandler` (:101), `DiscardChangesDialog` (:104) | **Yes — already shared** |

### 2. The `saving` arm is not a stylistic difference

This is the decisive point, and it is easy to miss because the two ladders *look*
like the same ladder — Task Create has four arms, Project Editor three, and the arm
that differs is the one both readers skim past.

- **Task Create**: `state.isSaving -> Unit`. Back is **ignored** while the save is in
  flight. The screen waits.
- **Project Editor**: `state.saving -> nav.back()`. Back **navigates away** while the
  save is in flight.

Project Editor's arm is not a different choice about the same situation — it is
**load-bearing for the post-save exit**. `ProjectEditorViewModel.save()` sets
`saving = true` (:143) and, on success, emits `ProjectEditorUiEvent.NavigateBack`
(:161 create mode, :179 edit mode) **without ever clearing `saving`** — the only
`saving = false` writes are the two failure handlers (:158 / :168). The screen maps that event to `Notification.NavigateBack`
(:476), `NotificationHost` invokes `onNavigateBack`
(`core/ui/components/NotificationHost.kt:213`), and `onNavigateBack` *is*
`guardedBack`: the screen binds `guardedBack` into the content's `onBack`
(`ProjectEditorScreen.kt:116`) and passes that parameter on as `onNavigateBack`
(:143). So the exit from a successful save travels the
`state.saving -> nav.back()` arm. If that arm were `Unit` — Task Create's semantics —
the exit would fall through to the dirty arm, and the dirty arm is still true after a
save: the baseline is captured when the project loads
(`ProjectEditorViewModel.kt:85-89`) and is not moved by a successful save, so
`isDirty` stays true (`ProjectEditorUiState.kt:36-42`). The screen would then ask
"discard changes?" about changes that were just saved — or leave, in the rare case
of a save that changed nothing.

Task Create has no such need: it exits on its own `Saved` event (:93-96) and
deliberately ignores Back while saving. The two writes it is in the middle of are
different ones — the save creates the task (`persist` → `createFromDraft`,
`TaskCreateViewModel.kt:88-92`) while the autosave writes the draft to the store
(`TaskCreateViewModel.kt:56-57`) — and the screen waits for the save rather than
navigate underneath it.

A shared ladder would therefore need *two* variants of the same arm — ignore, or
navigate — selected by a caller-supplied lambda. That is the same divergence with one
more parameter, not less code.

Two different things travel this one arm, and both have to keep working:

1. **The user presses Back during an in-flight save.** The screen navigates away
   while the save is still running. That is existing behavior — this decision does
   not change it, and it is not a defect report — but it is an allowance worth
   naming, and section 9 records the question of whether it was intended.
2. **The save succeeded.** The ViewModel emits `NavigateBack` while `saving` is
   still `true`, and the screen's own `guardedBack` handles it — the same arm.

So the arm carries two intentions at once ("leave now" for the user, "leave because
the save finished" for the ViewModel), and the flag that separates them is cleared
on *failure*, not on success (:158 / :168). A shared guard would have to preserve
both behaviors, which is why it needs the caller-supplied `onSavingBack` of
section 4 rather than one answer to one question.

### 3. The discard arm is feature-owned, and the issue says it must stay that way

Task Create's discard is not a navigation event; it is a **state mutation**. The screen
sends `TaskCreateIntent.Discard` (:141) and navigates away on the next line (:142).
The ViewModel sets `isDiscarded = true` synchronously and then *schedules* the
cleanup: it captures the draft being thrown away and launches
`forgetPendingAutosave(discarded) { clearDrafts() }` in the ViewModel's scope
(`TaskCreateViewModel.kt:250-266`), so the pending autosave write is suppressed
by the `clearingDrafts` marker (`DraftMviViewModel.kt:662`) and the persisted
draft cleared under the autosave lock — **asynchronously**. Navigation does not
wait for it. Project Editor has nothing to clear — it saves explicitly and keeps
no draft.

The acceptance criteria of #3376 require exactly this to stay feature-owned, and forbid
a draft-lifecycle abstraction. So the shared component would have to be handed a
`onDiscard` callback that the feature implements — which is fine as a callback, but it
means the component owns only the *ordering* of two feature-owned actions
(`showDiscard = false`, then the feature callback), i.e. roughly:

```kotlin
onDiscard = { showDiscard = false; onDiscardFeatureSideEffect(); back() }
```

which is what each screen already writes. Nothing is removed.

Two smaller variants deserve their own note, because they are the ones a reader
will propose. Both are *dialog* extractions: a shared host renders
`DiscardChangesDialog`, and each screen keeps its own ladder and its own discard
side effect. They differ in what the host decides.

The plain `visible`-flag host — the one that renders the dialog and decides
nothing — needs no `isSaving`, and it has real duplication behind it: the same
trivial wrapper is written three times. Task Create has a private
`DiscardChangesDialogHost` (`TaskCreateScreen.kt:197-209`), Project Editor an
inline block (`ProjectEditorScreen.kt:103-111`), and Saved Agenda a private
`ConfirmDiscardDialog` (`SavedAgendaScreen.kt:241-253`). One shared host would
delete about thirty-five lines of wrapper across three screens — gross, because the
shared host and the three call sites come back in its place.

That is a real cleanup, and it is *not* the guard this issue asks about: it
touches no arm of either ladder, and the back policy stays in the two screens
where it is today. It is also a change to a shared `core/ui` component's API and
to three screens — a different size of change than an evaluation. #3376 asks for
a minimal shared guard or a documented no-op, and this is neither, so the honest
place for it is its own change, not a side effect of this one. A reader who wants
it should take the three wrappers and the shared `DiscardChangesDialog` from this
entry, and leave the ladders alone.

The other variant — a host that also owns the dirty-arm decision — is ruled out
on its own terms. It would fire that decision ahead of the screen's own saving
branch, which changes behavior: Task Create must ignore Back while saving
(`TaskCreateScreen.kt:120`) and Project Editor must navigate
(`ProjectEditorScreen.kt:90`). So it needs `isSaving`, and with it the
divergence of section 4, which is the API this decision rejects.

Both variants also rest on already-shared ground. The dialog either one renders
is `core/ui/components/DiscardChangesDialog.kt`, and it is already shared by every
call site; what the variants would share on top of it is a wrapper. The back
handler whose callback leads to opening the dialog,
`core/ui/components/ImeAwareBackHandler.kt`, is already shared too — but it stays
where it is, in the screens (`TaskCreateScreen.kt:135`,
`ProjectEditorScreen.kt:101`, `SavedAgendaScreen.kt:147`), because it is a *back*
concern and the variants are dialog extractions. The ladder — the decision this
ADR is about — likewise stays in each screen.

### 4. What a shared component would actually have to look like

The smallest API that can serve both consumers without changing behavior:

```kotlin
@Composable
fun UnsavedChangesGuard(
    isDirty: Boolean,
    isSaving: Boolean,
    isNavigatingBack: Boolean,  // Task Create's re-entrancy flag; Project Editor: false
    onBack: () -> Unit,
    onSavingBack: () -> Unit,   // Task Create: {} — Project Editor: onBack
    onDiscard: () -> Unit,      // feature-owned side effect
    …
)
```

Six parameters, two of which exist only to express the divergence
(`onSavingBack`, and the *body* of `onDiscard` — both consumers need a discard
callback, but only one of them has something to clear), plus a third that only one
consumer needs
(`isNavigatingBack` — without it a shared ladder would open the discard dialog
during Task Create's post-`Saved` window instead of ignoring Back, because the
screen's own `isNavigatingBack -> Unit` arm would be gone), plus the dialog state
the component would have to own (`showDiscard`) or the caller would have to own
(and pass back in, adding a seventh parameter). The component would live in `core/ui`
while holding a lambda whose only meaningful implementation is in a feature — the
"coupling to feature-specific discard behavior" the issue rules out.

### 5. The size of what is left over

The residual duplication is a `when` block — four arms in Task Create, three in
Project Editor — plus three copies of the dialog wrapper, in a codebase where the *components* involved
(`DiscardChangesDialog`, `ImeAwareBackHandler`) are already shared and already used
by both. The predecessor ADR measured the same residue and reached the same verdict
from the Task Editor side ([#3311](https://github.com/gazon1/sing/issues/3311)).
Extracting the guard would move a handful of lines into `core/ui` and add a public
API surface to maintain.

Two smaller extractions are worth naming, because they are the honest alternatives
to "no extraction" — and neither is the guard this issue asks about:

- a shared **dialog host** would delete the three visible-flag wrappers —
  Task Create's private `DiscardChangesDialogHost` (13 lines), Project Editor's
  inline block (9 lines), and Saved Agenda's private `ConfirmDiscardDialog`
  (13 lines) — and leave every ladder in place. It is a ~35-line gross win on the
  dialog wiring alone, and it is the one honest alternative to "no extraction"
  in this entry; section 3 says why it belongs in its own change rather than in
  this one;
- a shared **`when` ladder** would move the decision logic into
  `core/ui` — minus the half of it that has to stay in the features as the
  divergence lambda of section 4 — and section 2 says why the two ladders are
  not the same ladder.

Either is a smaller change than a shared guard. The ladder is not worth
extracting on its own: the components underneath are already shared, and the
decision that is actually duplicated is the one the two features make
differently. The dialog host is a genuine three-copy duplication and deserves its
own change — but it is a different change from the one this issue asks about,
and it touches no ladder.

### 6. The third consumer does not help either

`SavedAgendaScreen.kt` (:133-137, :147, :248) also guards an unsaved edit, but it uses
a different mechanism entirely — its own `DialogState` with
`ActiveDialog.ConfirmDiscard`, no `saving` arm, and no separate discard side effect.
A third consumer with a *third* mechanism is evidence for the opposite of extraction.

The same file cuts the other way for the smaller variant: its private
`ConfirmDiscardDialog` (`SavedAgendaScreen.kt:241-253`) is the third copy of the
visible-flag wrapper, so the *wrapper* is duplicated three times. That makes the
dialog host a stronger candidate than section 3 first suggests — and still not
the guard.

### 7. The reuse levels, and the boundary this decision leaves

There are four levels of reuse in this area, and only two of them are candidates:

| Level | Verdict |
|---|---|
| `DiscardChangesDialog` (`core/ui/components/`) | Already shared — keep |
| `ImeAwareBackHandler` (`core/ui/components/`) | Already shared — keep |
| The Back decision ladder | **Rejected** — sections 2 and 4 |
| A shared visible-flag dialog host | Optional, separate change — section 3 |

The boundary this leaves:

- the **feature screen** owns the dirty / saving / back decisions and the
  navigation, and the **feature's ViewModel** owns the discard side effect — the
  screen only sends the intent;
- **`core/ui`** owns `DiscardChangesDialog` and `ImeAwareBackHandler`, and nothing
  else from this area.

A shared dialog host is an optional tidy-up, not a prerequisite for this
architecture: no new abstraction is required to complete #3376, and adding one
would not change any decision this entry makes.

### 8. What would change this decision

- A **fourth** editor with the exact ladder of one of these two — same `saving` arm
  outcome, same discard ownership — would make the shared component pay for itself.
- Project Editor's post-save exit being **decoupled from `guardedBack`** (a separate
  `onNavigateBack` that does not consult `saving`/`isDirty`) would remove the reason
  its `saving` arm differs, and would make the two ladders comparable. That is a
  behavioral change to Project Editor and out of scope here.
- Task Create's draft clearing being moved out of the discard path would remove the
  ownership difference — but the issue explicitly forbids moving it.
- A shared **dialog host** would not change this decision: it is a separate
  change, with its own scope, its own review and its own test pass.

### 9. Open questions this change does not answer

Two questions surfaced while writing this entry. Both are recorded rather than
fixed, because fixing either would change production behavior that this issue does
not touch.

- **Is Task Create's discard cleanup guaranteed to finish? No — and it now has
  its own issue ([#3380](https://github.com/gazon1/sing/issues/3380)).** `isDiscarded`
  is set synchronously, but the autosave cancellation and the draft clear are
  launched in the ViewModel's scope (`TaskCreateViewModel.kt:260-265`) while the
  screen navigates away on the next line, and that scope's `Job` is cancelled by the
  ViewModel at teardown (`MviViewModel.kt:122-141`). Every Nav3 entry owns a
  `ViewModelStore` (`Nav3State.kt:171`), so the store is cleared — and the cleanup
  cancelled with it — when the entry is removed. Nothing orders the teardown against
  the transition, so the discard carries no guarantee: a cancelled clear leaves the
  thrown-away draft in the store. That is a correctness question about scope
  lifetime, not about the guard, and it is
  [#3380](https://github.com/gazon1/sing/issues/3380).
- **Should a user-initiated Back be allowed during an in-flight save in Project
  Editor?** The arm navigates away, which is defensible (the save continues) and
  also surprising (the screen leaves while the save is still running). This entry
  leaves the behavior exactly as it is; whether it was intended is a separate
  question.

## Consequences

- **No production code changes.** Dirty / saving / clean / Back / cancel /
  confirm-discard behavior is preserved trivially, because nothing moved.
- **No new dependency**, no new public API in `core/ui`, no generic editor framework,
  no draft-lifecycle abstraction.
- The two ladders remain in `TaskCreateScreen.kt:117-124` and
  `ProjectEditorScreen.kt:88-94`. Each is local, readable, and its arms are explained
  by the neighbouring code.
- The `core/ui` duplication the predecessor ADR *did* find — `OverlayState` vs
  `DialogState` — is a separate finding and remains open.
- The next editor that needs this guard should copy the arm structure that matches its
  own semantics and cite this entry, rather than adding a parameter to a shared
  component until it fits.
- The three visible-flag wrappers around `DiscardChangesDialog`
  (`TaskCreateScreen.kt:197-209`, `ProjectEditorScreen.kt:103-111`,
  `SavedAgendaScreen.kt:241-253`) are left in place. One shared host would
  delete about thirty-five lines; that is a separate change, and section 3 says
  why it is not part of this one.

## Links

- Issue: https://github.com/gazon1/sing/issues/3376
- Predecessor decision (Task Editor boundary, #3311):
  [2026-12-05-the-task-editor-boundary-is-not-reusable-by-project-editor.md](2026-12-05-the-task-editor-boundary-is-not-reusable-by-project-editor.md)
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/screen/TaskCreateScreen.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/projects/presentation/screen/ProjectEditorScreen.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/projects/presentation/viewmodel/ProjectEditorViewModel.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/TaskCreateViewModel.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/agenda/presentation/screen/SavedAgendaScreen.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/components/DiscardChangesDialog.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/components/ImeAwareBackHandler.kt`
