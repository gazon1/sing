---
title: "Draft MVI stays app-owned"
date: 2026-11-28
status: accepted
tags: [mvi, draft, architecture, decision, extraction]
epic: "#3268"
issue: "#3272"
---

# Draft MVI stays app-owned

> Execution record for #3272, stage 3 of epic #3268. #3269 designed the boundary, #3270 extracted the
> MVI runtime into `:mvi`, and #3271 proved that runtime is independently consumable. This entry
> decides the separate question #3272 asks: whether the draft editor protocol belongs in that
> library too. The answer is no, and the issue's own escape clause — "This issue is deliberately
> allowed to conclude 'keep Draft MVI app-owned'" — is the outcome.

## Context

`DraftMviViewModel` looks like a reusable protocol: it is generic over the draft type `D`, the
intent `I` and the event `E`, it takes `restore`/`autosave`/`persist` as injected lambdas, and its
members read like an editor framework. On top of the extracted runtime it is the obvious candidate
for a second library module, `:mvi-draft`.

But the generic-looking surface sits on top of application machinery that is not generic:

- `Logger` (Kermit) is a constructor parameter, used by `onAutosaveError`.
- `persist` returns `Either<AppError, Unit>` — the application's error hierarchy.
- The constructor takes `crashReporter: CrashReportingPort` and derives the scope from
  `reportingScope(crashReporter)`, an application coroutine factory.
- `scope` is an `AutoCloseableCoroutineScope`, an application type, not `CoroutineScope`.
- `AppMviDiagnostics` — the library/app adapter from #3270 — is constructed inside the base.
- `persist` and the save path call `toMessage("Save failed")`, an application error-message mapping.

So the draft base is not "a library with an app adapter"; it *is* the app, one layer down.

## Idea

Inventory first, then decide. If the reusable core of the protocol can be named without dragging
app types through it, extract it. If the extension points that real subclasses actually use are the
app-shaped ones, extracting would mean generalising the API — which #3272 explicitly forbids ("Do
not generalize the API merely to make extraction possible").

## Decision

**Keep `DraftMviViewModel` and `DraftState` in `:shared`. Do not create `:mvi-draft`.**

### The inventory

Production subclasses of `DraftMviViewModel` — exactly two:

| Subclass | File | Overrides used | Base helpers used |
|---|---|---|---|
| `TaskCreateViewModel` | `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/TaskCreateViewModel.kt` | `validate`, `persist`, `onSaved`, `onAutosaveError`, `onIntent` | `forgetPendingAutosave(discarded) { clearDrafts() }` |
| `NoteEditor` | `shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/presentation/viewmodel/NoteEditor.kt` | `validate`, `persist`, `onSaved`, `onAutosaveError`, `onAutosaved`, `onIntent` | `launchDraftEffect(...)` (AI actions) |

`onIntent` is `MviViewModel`'s, not the draft base's — it is listed because both subclasses use it,
and it is inherited unchanged from the already-extracted runtime.

Extension points offered by `DraftMviViewModel`:

| Member | Visibility | Kind | Used by production subclasses |
|---|---|---|---|
| `validate(draft: D): String?` | `protected abstract` | abstract | both |
| `persist(draft: D): Either<AppError, Unit>` | `protected abstract` | abstract | both |
| `onSaved(saved: D): D?` | `protected open` | hook | both |
| `onAutosaved(current: D)` | `protected open` | hook | `NoteEditor` only |
| `onAutosaveError(e: Throwable)` | `protected open` | hook | both |
| `clearAutosave()` | `protected open` | hook | neither |
| `forgetPendingAutosave(draft, clear)` | `protected` | helper | `TaskCreateViewModel` only |
| `launchDraftEffect(key, operation)` | `public` | helper | `NoteEditor` only |
| `updateDraft` / `dismissError` / `save` | public | entry points | both |
| `open` / `discard` | public | entry points | `NoteEditor` only |

`launchDraftEffect` is declared public, not protected — the only production caller is `NoteEditor`
itself, but the visibility is the base's, and the inventory records what the code says rather than
what it might say. The two entry-point rows are split because `open` and `discard` are the note
editor's own — `openEditor` switches the edited entity and `closeEditor` reverts to the last
checkpoint — while the task create editor never switches entity and never discards.

`DraftState` is `internal class DraftState<S>` — application-internal bookkeeping, not a public type.
Its `checkpoint` semantics are "last successful save", not undo/redo, and #3272 forbids changing
that. It is not made public.

`DraftUiEvent`, named in #3269's inventory, is not a type: the base class's kdoc referred to it,
and the reference pointed at nothing. The event types are the subclasses' own
(`TaskCreateUiEvent`, `NotesUiEvent`); the reference is gone.

### Why the extraction fails

1. **Two of the two extension points that matter are app-typed.** `persist` returns
   `Either<AppError, Unit>` and `validate` returns an application-formatted message; `onAutosaveError`
   is fed by an application `Logger` that is a constructor parameter. To extract, the library would
   have to define its own result type and its own logger seam — the "generic result hierarchies"
   that #3272 names as a reason to leave the code alone.
2. **The class mixes protocol and persistence policy.** `forgetPendingAutosave(draft) { clear() }`
   couples the base's write ordering to the app's draft store; the clear callback is app logic
   invoked under the base's `writeLock`. That lock is the whole correctness story of the autosave
   (a later write must be the last write), so it cannot be split away from the store interaction.
3. **The scope type is an application type.** `AutoCloseableCoroutineScope` is the app's
   closeable-scope; #3270 deliberately narrowed the library's scope to plain `CoroutineScope`.
   Re-introducing an app-owned scope type into a "library" module would undo that narrowing.
4. **There is no second consumer.** The only consumers are two screens of the same application.
   #3271 established that the library's reusability must be *proven* by an independent consumer,
   not asserted; the draft protocol has none, and inventing one (a sample editor) would be exactly
   the "generalise the API to enable extraction" the issue forbids.
5. **The behaviour matrix is the deliverable, and it is app behaviour.** Restore-before-autosave,
   silent autosave, explicit-save checkpoint, discard-as-revert-to-checkpoint, entity switching,
   pending-autosave invalidation and concurrent-write ordering are pinned by
   `DraftMviViewModelTest` and by `BehaviorMatrixGate`/`BehaviorMatrixDriftTest`. Moving the class
   would move a large, app-shaped test suite behind a boundary it does not fit.

### What is kept, and what stays

- `DraftMviViewModel` and `DraftState` stay in `:shared/commonMain/kotlin/com/singularity/todo/core/ui/`.
- The base continues to build `AppMviDiagnostics` from the injected `CrashReportingPort` — the
  adapter seam #3270 established stays the single point where the two vocabularies meet.
- The public API of the draft base is unchanged. No new members, no renamed members, no widened
  visibility.
- `DraftState` stays `internal`. No undo/redo semantics are introduced; `discard` still means
  revert to the last successful checkpoint.

## Rationale

The issue's acceptance criteria are conditional on a clean boundary existing, and the last one is
explicit: "If no clean boundary exists, the issue closes as not planned with the evidence
documented." The clean boundary does not exist, because the parts of the class that look generic
(`persist`, `validate`, `onAutosaveError`, the scope) are exactly the parts that are app-typed.

An extraction that would work is easy to write and expensive to keep: define a library-side
`DraftResult` and a library-side `DraftLogger`, adapt `AppError` and Kermit into them in `:shared`,
and move the class. That is a genuine redesign of a contract with two consumers and a pinned
behaviour matrix — a large change whose only beneficiary is a hypothetical second consumer. That is
the trade #3272 tells us not to make.

The cost of this decision is deliberately small and bounded: `DraftMviViewModel` cannot be reused
outside this application today. If a real second consumer ever needs draft editing, the correct
move is to extract the *behaviour* (restore/autosave/checkpoint ordering) with that consumer
present as evidence — not to pre-extract a protocol nobody has asked for.

## Consequences

- `:mvi` keeps exactly one responsibility: the MVI runtime. `mvi-draft` does not exist.
- The draft protocol stays inside the application, where its app-typed extension points are honest
  about what they are.
- `DraftMviViewModelTest` and the behaviour matrix keep their current shape and remain the
  regression net for restore/autosave/save/checkpoint/discard/entity-switching/pending-autosave/
  concurrent-write semantics. No test was moved, renamed or weakened by this decision.
- `DraftState` stays `internal`; no consumer needs it publicly.
- The app keeps `Logger`, `AppError`, `CrashReportingPort`, `reportingScope` and
  `AutoCloseableCoroutineScope` where they are. #3272's scope item 4 ("remove direct Kermit and app
  CrashReportingPort dependencies from any candidate reusable Draft layer") has no candidate layer,
  so there is nothing to remove them from.
- If a second real consumer for draft editing appears, the extraction decision reopens with that
  consumer as evidence — the same bar #3271 set for the runtime.

## Links

- Epic #3268; design #3269; extraction #3270; consumer proof #3271; draft decision #3272.
- ADR `2026-11-27-mvi-library-module-boundary.md` — the boundary this decision respects.
- ADR `2026-11-28-mvi-runtime-lives-in-its-own-module.md` — the runtime extraction and the
  `CoroutineScope` narrowing.
- ADR `2026-11-28-a-second-module-proves-the-mvi-library-boundary.md` — the consumer-proof bar.
- ADR `2026-11-26-what-a-draft-subclass-may-override.md` — the extension-point contract.
- ADR `2026-11-26-the-draft-keeps-one-value-and-one-snapshot.md` — checkpoint semantics.
- ADR `2026-11-26-the-pending-autosave-is-forgotten-by-the-clear.md` — pending-autosave invalidation.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/DraftMviViewModel.kt` — the class.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/DraftState.kt` — the internal bookkeeping.
- `shared/src/commonTest/kotlin/com/singularity/todo/core/ui/DraftMviViewModelTest.kt` — the
  behaviour matrix.
