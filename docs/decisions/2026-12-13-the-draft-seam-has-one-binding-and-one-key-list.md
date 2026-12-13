---
title: "The draft seam has one binding and one list of editor draft keys"
date: 2026-12-13
status: accepted
tags: [drafts, di, isolation, testing]
issue: "#2549"
---

# The draft seam has one binding and one list of editor draft keys

## Context

Three things about the draft seam were left unpinned.

**The store.** The port used to be bound twice, unqualified: the core module
published the bare `DataStoreDraftStore` — the store whose keys are the bare
names — and the tasks module published `UserScopedDraftStore`, the wrapper
that prepends the current user's id to every key so drafts are isolated per
user and per profile. Koin resolves a duplicate definition by overriding the
first with the second, silently, so which one the app got was a property of
the module list rather than of a decision. The two bindings were merged on
2026-11-05 (`#2548`): the bare store is bound under its own type, and the
port is bound to the wrapper. The graph has resolved the wrapper ever since.

What that left behind is the hazard without the guard. The resolution is
still a property of the module list, and a second unqualified binding would
replace the wrapper with the bare store without a word — and the bare store
shares its `DataStore<Preferences>` with the app's settings, so a
prefix-scoped clear over it with an empty prefix reaches every preference key
in that file, the settings included. Nothing in the graph says which store the
app gets, and nothing fails if the answer changes.

**The reset's clear.** The reset emptied the user's draft namespace with
`clearPrefix("")`. Because the port resolves to the wrapper, the empty prefix
became the user's own prefix, so the clear reached the user's drafts and not
the settings — but only because of a binding decision taken three layers
away. A clear that names what it removes does not depend on that.

**The keys.** The instrumented harness kept its own list of the prefixes the
task editor restores from, so a test could open the editor on an empty draft.
The list was written by reading the app's, and nothing made the two agree. A
new prefill key reaches the app and not the harness, and the harness then
clears a namespace the editor no longer reads while the editor restores a
draft the harness believed it had removed — a failure that looks like a flake
on a busy device rather than like a stale list.

## Idea

Make both decisions explicit and put them where the app can see them: one
binding for the port, resolvable without reading the module list, and one
list of the keys the editor restores from, published by the app.

## Decision

**One binding.** The port is bound once, in `core/di/CoreDiModule.kt`:

```kotlin
single { DataStoreDraftStore(get(), Logger.withTag("DraftStore")) }
single<DraftStore> { UserScopedDraftStore(get(), get<DataStoreDraftStore>()) }
```

The bare store is bound under its own type, so it can only be reached as the
wrapper's delegate — a delegate resolved as the port would be the wrapper
itself. `DraftStoreGraphTest` counts the port's declarations where they are
made — in the modules, before anything is loaded — because a loaded graph
keeps only the *surviving* definition: Koin replaces a duplicate silently,
so a second unqualified binding would not be visible in the registry. The
test also reads the resolution off the built graph and asserts that the port
resolves to the user-scoped wrapper, and the answer is written down next to
the binding.

The graph that test builds is the production composition: the desktop
application's own platform module, logging module and domain modules, in the
application's own order (`main.kt` composes them that way, and the order is
what decides a duplicate). The platform module is the production one, built
against a temporary application root; the application adds the release gate
and the ACP bridge on top, and neither binds the port, so the resolution is
the same with or without them.

**And the sources say how many there are.** A module holds one mapping per
type, so two declarations of the port *inside* one module collapse into one
before anything is loaded - the graph cannot see them apart, and neither can
the count above. The sources can: `DraftStoreDeclarationTest` counts the
declarations of the port in the production sources (`:shared`, `:core-domain`,
`:core-database`, `:mvi`) and fails on a second one, wherever it is written.
The two rules together say what the issue asked for: one declaration, and one
resolution.

**What the graph resolves, before and after this change.** The two bindings
were merged on 2026-11-05 (`#2548`), and the base of this change already
carries the merged form: `core/di/CoreDiModule.kt` binds the bare store under
its own type and the port to the wrapper, and the tasks module binds neither.
So the port resolved the user-scoped wrapper before this change, and it
resolves to the same wrapper after it. The keys on disk are the wrapper's keys
in both cases — the prefix was already there — and no draft written before
this change becomes unreadable because of it. This change adds the proof and
the key list; it does not move the binding.

**One list.** `TaskDraftKeys` — the app's owner of the draft key names — gains
`EDITOR_RESTORE_PREFIXES`: the keys the task editor restores from. The
per-section key is a prefix (`AGENDA_SECTION_PREFIX`), because the section
ids are not known ahead of time. The instrumented harness asks the app for
the list and keeps no copy of it.

**The reset clears that list.** The profile reset clears the editor's draft
prefixes and nothing else. The store shares its file with the settings, and a
clear that names the drafts it removes cannot reach the settings — and the
settings are not the profile's content.

## Rationale

The duplicate binding was a load-order accident with a security flavour: the
isolation the app's own decision record describes depended on the module list,
and nothing in the graph said so. `#2548` fixed the binding; what was missing
was the proof that it stays fixed. Pinning the resolution to a test is that
proof: the test fails the moment a second unqualified binding appears, and it
fails with the graph in hand rather than with a symptom in a flow.

The key list is the same shape of problem. A list that is copied is a list
that drifts, and the drift shows up as a flake. Publishing the list from the
app means a new prefill key is cleared by the harness the moment it reaches
the app — the harness does not have to be touched, which is the whole point of
the change.

The reset's clear was the sharpest edge of the first defect, and it is worth
being precise about what it does now: the drafts of the active profile go,
the settings stay. `ProfileResetReachesTheWholeProfileTest` asserts both
against a real `DataStore` file, because the defect is about which keys a
clear reaches and a fake that stores drafts in a map of its own cannot show
that the settings are in the way.

## Consequences

- The resolution is pinned. The graph test counts the declarations of the
  port, and the source rule counts them in the tree, so a second declaration
  fails one of the two instead of quietly replacing the wrapper — and a draft written under one profile is not readable under
  another, which a test says too: the wrapper is in the graph, and the wrapper
  is what scopes the key.
- The reset's clear names the drafts it removes: the editor's published
  prefixes. That is the same set of keys the empty prefix reached, and it no
  longer depends on the binding to scope it. A draft kind outside the list
  survives a reset — an ownership contract to keep when a new one appears.
- The harness holds no list of draft keys. It clears what the app says the
  editor reads.
- The key names on disk are unchanged: a draft written before the change
  still loads. The key *shape* did not change either — the port resolved the
  wrapper before this change too.
- The bare `DataStoreDraftStore` is now reachable only as a delegate. A caller
  that wanted the un-scoped store has to ask for it by its own type, and can
  see that it did.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/di/CoreDiModule.kt`
  — the one binding
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/model/TaskDraftKeys.kt`
  — the one list
- `desktopApp/src/jvmTest/kotlin/com/singularity/todo/DraftStoreGraphTest.kt`
  — the graph, read off the real application graph
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/DraftStoreDeclarationTest.kt`
  — the declarations, counted in the sources
- `androidApp/src/androidTest/kotlin/com/singularity/todo/testing/InstrumentedTestBase.kt`
  — the harness, asking the app
- `2026-09-22-repository-user-stamping-and-usercase-currentuser-removal.md`
  — the record this amends
