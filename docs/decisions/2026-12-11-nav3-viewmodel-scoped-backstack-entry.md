---
title: "A Nav3 back stack entry is the unit of ViewModel scope"
date: 2026-12-11
status: accepted
tags: [architecture, navigation, nav3, viewmodel, koin]
---

# A Nav3 back stack entry is the unit of ViewModel scope

## Context

Navigation 3 gives every `NavEntry` its own `ViewModelStore` only if the graph asks for
one — `rememberViewModelStoreNavEntryDecorator()`. Nothing in nav3 provides that scoping
by itself, and the two platforms disagreed about it for a month: Android applied the
decorator, Desktop did not, and the Desktop files *claimed* in their KDoc that "each
`NavDisplay` entry already has proper per-entry ViewModel scoping".
`NestedEntryViewModelScopeTest` (`desktopApp/src/jvmTest/.../NestedEntryViewModelScopeTest.kt`)
measured the claim and found it false: on Desktop a nested entry inherited the store of
whatever was above it.

The failure this produced was not cosmetic. Koin keys a ViewModel by its **class alone** —
the parameters passed to `parametersOf(...)` are creation-time inputs, not part of the key.
Two entries that share a store therefore get the *same* ViewModel instance: the second
screen silently reuses the first one's state, with the first one's parameters. The agenda
was the visible symptom — switching tabs recomposed `AgendaScreen(AgendaPresets.Inbox)`
but reused the boot-time `AgendaViewModel`, so no tab ever re-evaluated its own sections
(ADR `2026-09-30-nav3-need-viewmodelstore-decorator`).

Three ADRs have since fixed the *symptom* on one graph or one platform
(`2026-09-14-nav3-vm-store-decorator-fix`, `2026-09-30-nav3-need-viewmodelstore-decorator`,
`2026-10-02-nav-entries-dedup-deferred`). What none of them states is the **rule** the
fixes obey — so every new graph, every new screen and every review of them has to
re-derive it, and the derivation is exactly where the bug came from.

The question this record answers: *what is the unit of ViewModel scope in this app?* The
answer has to be one thing, because the alternative is true on one screen and false on the
next.

## Idea

Three candidates are defensible on their own:

- **The route type.** `TaskDetailViewModel` is one class, so one instance per type. Wrong
  for every screen that shows an id: two open tasks would share one ViewModel.
- **The parameter set.** `parametersOf(taskId)` looks like a scope, but Koin does not key
  on it. Making it a scope means a custom ViewModel factory keyed by the parameters — the
  screen's identity would then live in the DI graph instead of in the route.
- **The back stack entry.** Every entry of a stack is a distinct key, and the entry is
  what the ViewModel-store decorator scopes. Two entries of the same type are two stores;
  one entry is one store.

## Decision

**The unit of ViewModel scope is the back stack entry — one route key instance in one
stack.** Not the route type, not the feature, not the tab, not the window.

The rules that follow from it:

1. **Every `NavDisplay` applies the store decorator first.** The outer graph applies it in
   `Nav3State.toDecoratedEntries` (`feature/nav/Nav3State.kt`); every nested graph applies
   `rememberAppEntryDecorators()` (`feature/nav/NavEntryDecorators.kt`), which is the same
   decorator, first in the list. A nested graph that skips it inherits the outer store and
   breaks rule 2 without any visible error at the call site.

2. **Parameters are inputs, not identity.** `koinViewModel { parametersOf(taskId) }` does
   not scope anything. What scopes the ViewModel is the entry's store; the parameters only
   decide *how* the instance is built when the entry's store creates it for the first time.
   Two entries of the same route type with different parameters are two ViewModels only
   because they are two entries.

3. **Identity rides on the route.** A screen whose state depends on an id must be reached
   through a route that *carries* that id — `TasksRoute.Detail(taskId)`,
   `ProjectsRoute.Detail(projectId)`. A route that carries no parameter cannot have two
   live instances with different state; if it needs them, the parameter has to be added to
   the route first. The agenda does this today: `AgendaStartRoute.SavedAgendaResults`,
   `.SavedAgendaEdit` and `.SavedAgendaCreate` are three routes that all map to
   `SavedAgendaScreen` with a different `SavedAgendaScreenMode` — three entries, three
   `SavedAgendaViewModel` instances.

   The identity is the **whole** key, not a chosen field of it: `TasksRoute.Detail(taskId)`
   and `TasksRoute.Detail(taskId, sourceViewId = …)` are two keys and therefore two
   entries and two `TaskDetailViewModel` instances. A parameter added to a route splits
   the ViewModel it identifies.

4. **State that outlives an entry does not live in an entry-scoped ViewModel.** When the
   entry leaves the stack, its ViewModel is cleared with it (ADR
   `2026-09-18-vm-scope-cancellation-oncleared`, `2026-09-22-canonical-vm-scope-pattern`).
   State that must survive a route change, a tab switch or a screen swap belongs to a
   shared owner — a repository, or a scope explicitly hoisted above the entry — not to the
   ViewModel of the entry that happens to be on top.

5. **Sharing between two entries goes through the shared owner, never through the
   ViewModel.** Hoisting a ViewModel so two screens can see it reintroduces exactly the
   cross-screen leak the decorator was added to remove; passing the same `parametersOf` to
   two entries does nothing at all, because the parameters are not the key.

## Rationale

- **It is the only candidate that matches how the frameworks actually key things.** nav3
  keys entries by the route key; Koin keys ViewModels by class. The entry is the one place
  where the two meet: a store per entry turns "one class" into "one class per entry"
  without teaching DI about screens.
- **The alternatives put screen identity in the wrong place.** Keying by parameters
  (idea 2) makes the DI graph the owner of navigation identity: every screen that wants a
  second instance needs a second key type, and the route stops being the thing that says
  *what* is on screen. The route already answers that, and it is serializable, saved,
  restorable and inspectable in a back stack dump.
- **Rule 4 follows from the store's lifetime, not from taste.** `ViewModelStore.clear()` is
  called when the entry is removed; anything the ViewModel holds dies with it. A ViewModel
  that is expected to outlive its entry is a ViewModel in the wrong scope, and the symptom
  (state vanishing on back navigation) is indistinguishable from a bug in the screen.
- **The rule is checkable.** Every claim in it has a measurement behind it:
  `NestedEntryViewModelScopeTest` for rule 1, the agenda's per-tab behaviour for rule 2,
  `SavedAgendaScreen`'s three routes for rule 3.

## Consequences

### Positive

- One sentence answers "who owns this ViewModel?" — the entry that shows it — which is
  the question every screen author and every reviewer was re-answering from scratch.
- A new nested graph that forgets the decorator is caught by review against rule 1, and by
  `NestedEntryViewModelScopeTest` for the shared helper.
- Screens that need per-instance state get it by construction: the route carries the id,
  the entry carries the store, the store carries the ViewModel.

### Negative / costs

- **The same screen reached by two routes gets two ViewModels.** `SavedAgendaScreen` is
  three routes and three instances. That is the price of rule 3, and it is paid only in
  memory and duplicated in-flight work — the repository stays the single source of truth,
  so the duplicated instance holds no unique data.
- **Two instances of a screen can be alive at once**, and each holds its own subscriptions
  and coroutines. Entry-scoped ViewModels must therefore cancel their work when cleared
  (the canonical scope pattern), not when the user "finishes" with the screen.
- **A ViewModel's state does not survive the entry.** Rule 4 pushes state that must survive
  into repositories, which is the intended direction but adds ceremony to screens that
  used to keep a draft in the ViewModel.
- **Route changes are not free.** Changing the route key of a screen that holds state in a
  ViewModel drops that state, because it is a different entry. Screen identity changes must
  be treated as a state-losing change.

### What a reviewer checks

- A new nested graph passes `rememberAppEntryDecorators()` to its `NavDisplay`.
- A screen whose state depends on an id is reached through a route that carries the id.
- A ViewModel that must outlive its entry is not a ViewModel (it is a shared owner, or the
  state lives in a repository).
- No two entries are expected to share one ViewModel instance by way of `parametersOf`.

## Links

- `docs/decisions/2026-09-14-nav3-vm-store-decorator-fix.md` — the decorator on both levels
- `docs/decisions/2026-09-30-nav3-need-viewmodelstore-decorator.md` — the decorator applied
  unconditionally by the outer graph
- `docs/decisions/2026-10-02-nav-entries-dedup-deferred.md` — the Desktop/Android split and
  the measurement that found the missing decorator
- `docs/decisions/2026-09-22-canonical-vm-scope-pattern.md` — the scope a ViewModel owns
- `docs/decisions/2026-09-18-vm-scope-cancellation-oncleared.md` — what happens when the
  entry is cleared
- `docs/decisions/2026-09-06-koin-vm-viewmodelof-koinviewmodel.md` — Koin's ViewModel DSL
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/nav/NavEntryDecorators.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/nav/Nav3State.kt`
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/feature/nav/NestedEntryViewModelScopeTest.kt`
- Skill `singularity-todo-nav3-decorators`
