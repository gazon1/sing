---
title: 'The editor''s draft session is pinned to the profile it was opened in'
date: 2026-12-16
status: accepted
tags: ['drafts', 'profile', 'navigation', 'tasks']
issue: '#3615'
---

# The editor's draft session is pinned to the profile it was opened in

## Context

A draft is the text a person typed and did not finish. It belongs to the profile
the person was in when they typed it, and it is stored in the namespace of that
profile: `UserScopedDraftStore` prefixes every key with the identity, so the draft
of one profile is invisible to the other.

The store read that identity **on every operation**, from
`currentUser.scopedUserId.value`. That value is the ambient one, and it moves.

### The lifecycle of a profile switch

Traced, because the defect is only a defect if the editor outlives the switch:

1. The switcher is a **menu entry** (`AppDestination.ProfileSwitcher`, in
   `DestinationKind.menuEntries`), not a tab.
2. `NavigationPolicy.resolve` therefore answers `OpenAction.SwitchTab` for it, and
   `Navigator.open` calls `Nav3State.onTabTapped` — the other tab's stack is
   **kept**, not popped.
3. `Nav3State.getTopLevelRoutesInUse()` keeps the per-tab stacks, and every entry
   is decorated with `rememberViewModelStoreNavEntryDecorator`, so the ViewModel
   of an entry that is still on a stack is still alive.

So the create editor — its ViewModel, its autosave collector, its debounce — is
alive across the switch, and it keeps writing.

### The write that moved

The autosave fires 500 ms after the last keystroke. If the switch happened in that
window, the write went to the store after the switch, and the store named the
namespace **then**: the new profile's. The draft of one profile landed in the
other one's namespace, and the next editor in that profile restored text the
person never typed there.

`scopedUserId` lags a switch by up to one dispatch (`ProfileAwareCurrentUser`
updates it from an asynchronous collector), so the window is not one instant — it
is the whole time between the switch and the next write.

The read side had the same shape: the editor restored its draft from the ambient
namespace at construction, and could restore from a namespace that was not its
own.

## Idea

1. **Pin the namespace to the session.** The editor binds the store to the
   identity that is active when the editor opens, and every write of the session
   goes through that binding. The switch moves the app; it does not move an open
   editor's draft.
2. **Leave the global identity semantics alone.** A write that no editor owns —
   the agenda's prefill draft, the profile reset's cleanup — still belongs to the
   profile that is active when it happens. The store's own contract does not change.

## Decision

`DraftStore` grows one method:

```kotlin
fun bindToSession(): DraftStore = this
```

It returns a handle bound to the namespace the calling session owns. A store that
has no namespace to bind returns itself — the default, so every existing fake and
every non-user-scoped store keeps working unchanged.

`UserScopedDraftStore` implements it: the bound handle reads the identity **once**,
when the handle is made, and keeps it. A handle that is already bound stays bound —
a session that asked for a handle asked for *that* namespace, not for the one that
happens to be active now.

`TaskCreateViewModel` takes the handle at construction — as a defaulted
constructor parameter, so that a test which builds the ViewModel exercises the
production path — and uses it for the three places that write:

- the **restore** (the namespace the editor opens in),
- the **autosave** (the namespace the editor writes in),
- the **discard cleanup** (the namespace the editor clears; the cleanup still runs
  on the `TaskDraftWriter`, which is what lets it outlive the editor).

The identity is sampled at the moment the session starts, which is the moment the
restore already read it. `liveScopedUserId` is not substituted: it is a flow, and a
session binds to one value, not to a stream.

## Rationale

The draft is the session's own work. The session that restored a draft from one
namespace and then wrote it into another has moved a piece of work across a
boundary the user did not cross — and the boundary is the thing that keeps one
profile's data out of another's.

Sampling the identity once is the smallest honest answer. The alternative — reading
the ambient identity on every write — is what made the draft follow the switch; and
the alternative of reading `liveScopedUserId` on every write would only move the
window, not close it: a write is a moment, and the moment has one identity.

Binding in the editor rather than in the DI graph is deliberate. A graph binding
would be invisible to a unit test: the test would have to reach for the graph to
see the behaviour, and the behaviour is the editor's. The default parameter keeps
the production path in the test that constructs the editor.

## Consequences

- An editor that is open across a profile switch keeps writing into the profile it
  was opened in. The user who switches profiles and comes back finds their draft.
- The editor does not *follow* a profile: it is pinned to the one it was opened in.
  A new editor (a new ViewModel) binds to the profile that is active when it opens.
- The agenda and the calendar still write their prefill drafts through the ambient
  store: those drafts belong to the flow that wrote them, and the flow is short.
- Committed content is out of scope: a task or a note that was **saved** belongs to
  the profile it was saved in, and that is the repository's own scoping, not the
  draft's. This decision is about the draft of an editor that is still open.
- `DraftStore` grew a method. It has a default, so no implementation had to change,
  and a store that is not user-scoped answers it with itself.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/draft/UserScopedDraftStore.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/TaskCreateViewModel.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/tasks/TaskCreateDraftOwnershipTest.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/draft/DraftSessionBindingTest.kt`
- Issue #3615
