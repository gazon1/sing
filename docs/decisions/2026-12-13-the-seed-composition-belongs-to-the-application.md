---
title: The seed composition belongs to the application, not to the sync engine
date: 2026-12-13
status: accepted
---

## Context

`core/sync/SeedPlanner.kt` held the one-time upload of the data a device already had
before the user signed in (REQ-OS-013). It took five feature repositories as constructor
arguments and read their tables itself:

```kotlin
SeedPlanner(
    stateRepository = get(),
    enqueue = { entity -> get<SyncEngine>().enqueue(entity) },
    taskRepo = get<TaskRepository>(),
    noteRepo = get<NotesRepository>(),
    projectRepo = get<ProjectsRepository>(),
    tagRepo = get<TagsRepository>(),
    tagGroupRepo = get<TagGroupRepository>(),
)
```

The planner's own KDoc owned the break: "`core` does not depend on `feature` as a rule,
and this class breaks it". The rule was broken for a reason that was not a rule at all:
the planner is not a sync mechanism, it is a statement about which features of *this
product* have data worth uploading, and in what order that data is queued.

The cost of the break was not the import. It was that the sync layer could not be read
without knowing the product: the transport, the queue, the retry and the conflict rules
all sat in the same package as the decision "tasks, then notes, then projects, then tags,
then tag groups", and a change to that decision looked like a change to the sync engine.

The epic above this issue (#3510) asks for one-way boundaries and an explicit application
orchestration layer, and names this file as the first confirmed example.

## Idea

1. **Move the planner out of `core/sync`** into an application package, feature imports
   and all. The sync engine keeps the mechanics; the product composition moves with the
   product.
2. **A contributor interface in `core/sync`, implementations outside it.** The planner
   asks its contributors for the documents they own; the application says who the
   contributors are.
3. **A registry of providers** — each feature registers a seed source, and the planner
   collects them.

## Decision

**Option 2 — the mechanics stay, the composition moves to an explicit application package.**

`core/sync` keeps `SeedPlanner` and gains one small interface, `SeedContributor`: the
document type a contributor produces, and how to read the documents this device already
holds. The new package `com.singularity.todo.bootstrap` holds `AppSeedComposition`: the
declared seed types in the declared order, the set a profile is incomplete without, the
repository adapters, and the validation that a mandatory contributor is present.

The composition is assembled explicitly in the existing composition root
(`core/di/SyncDiModule.kt`), which is where the sync slice is wired today. There is no
runtime discovery and no reflection: the list of contributors is a list of expressions.

## Rationale

Option 1 moves the problem rather than solving it. The file would no longer break the
rule, and the break would still be there — one package up, with the same five
repositories and the same product decision, just not in a package that admits to being
about the product.

Option 3 is the shape of the failure this issue exists to remove. A registry is a list
that nobody can read: the order of the seed becomes the order of the registration calls,
which are spread over the feature modules, and the failure mode of getting it wrong is
"one type is silently not seeded". The seed's failure mode is data that never reaches
the server, and it is invisible from the device: the profile looks complete, the scope is
marked seeded, and nothing ever comes back for the documents that were left behind. A
decision that is easy to get wrong and impossible to see is a decision that should be one
list in one file.

Option 2 keeps the two things apart that are actually apart. The mechanics — queue
everything, mark the scope only after everything is queued, per scope, resumable — are
the sync engine's business and are unchanged. The composition — which features, in which
order, which are mandatory — is the application's business, and it is now written down
in one file where a reader can see the whole answer.

The interface is deliberately tiny. A contributor knows its document type and how to
read its documents, and nothing else: not the outbox, not the push path, not the marker.
That is what keeps `core/sync` free of feature imports while the application keeps the
whole answer in one place.

The declared document type is a contract, so the planner checks it: every document a
contributor returns must carry the type the contributor declared. The check lives at
the seam between the mechanics and the contributors, once, rather than in each
repository adapter — a contributor wired to the wrong repository is a wiring mistake,
and it must fail where it is made rather than upload a document of a type the seed
never meant to send.

## Consequences

- `core/sync` no longer imports a feature repository or a feature model for the seed.
  `SyncDocumentWriter` still does — it is the *apply* path, the table of which
  repository stores which type, and it is a separate concern from the seed.
- The seed order, the mandatory set and the time-entry exclusion are stated in
  `AppSeedComposition` rather than implied by the order of a `buildList` block.
- A composition that is missing a mandatory contributor throws when it is built, where
  the mistake is, instead of seeding an incomplete profile quietly.
- A contributor that returns a document of another type fails the seed before anything
  is queued: the mismatched document does not reach the outbox, and the scope is not
  marked seeded.
- `AppSeedComposition.SEEDED_TYPES` replaces `SeedPlanner.SEEDED_TYPES` as the list the
  pull-handler dispatch test compares against. The comparison itself did not change: a
  seeded type with no pull handler still stalls the receiving account's cursor.
- The wire format, the Room schema, the persisted seed marker, the push path and the
  retry semantics are untouched. The seed uploads the same documents, in the same order,
  with the same marker semantics.

## Links

- #3507 — the issue this implements; #3510 — the epic above it.
- `2026-10-06-the-sync-engine-needs-the-repositories-and-the-repositories-need-the-engine`
  — the other half of the same boundary: the engine holds no repositories, and this
  decision is what lets the seed hold no repositories either.
- #177 — time entries are appliable and deliberately not seeded; the asymmetry is pinned
  by `SyncBootstrapperDispatchTest`.
