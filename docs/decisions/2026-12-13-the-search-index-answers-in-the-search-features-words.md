---
title: "The search index answers in the search feature's words"
date: 2026-12-13
status: accepted
tags: [search, architecture, testing]
issue: 3506
---

# The search index answers in the search feature's words

## Context

`core/search/SearchTextIndex` was a contract in the features' vocabulary:

```kotlin
fun observeTasks(query: TextMatchQuery): Flow<List<IndexedRecord<Task>>>
fun observeNotes(query: TextMatchQuery): Flow<List<IndexedRecord<Note>>>
fun observeProjects(query: TextMatchQuery): Flow<List<IndexedRecord<Project>>>
fun observeTags(query: TextMatchQuery): Flow<List<IndexedRecord<Tag>>>
```

The core package therefore owned an API it could not answer in its own words,
while the implementation of that API — `feature/search/data/SearchTextIndexImpl` —
lived in the feature and imported all four feature models. The dependency
pointed the wrong way, and the only thing that kept it compiling was that both
packages sat in the same module.

The index is a cross-feature read: the search screen reads tasks, notes,
projects and tags, and it reads them through one query. It is not a neutral
low-level primitive that happens to return four kinds of rows — the four kinds
are the whole point of the contract.

The audit that found this is #3506, a child of the epic #3510.

## Idea

Let the search feature own the contract that speaks in its models, and let the
infrastructure keep the mechanics that are genuinely neutral — the FTS DAO,
its rows, and the byte-to-character conversion of the offsets.

The move is a move of a door, not a rule about the whole repository. Where the
real boundaries of the code are drawn is a question of the spike #3525 and of
the epic #3505; this change answers the narrower question — who owns the
contract of the search — and leaves the wider one where it belongs.

## Decision

1. **The port moves to the feature.** `SearchTextIndex` lives in
   `shared/src/commonMain/kotlin/com/singularity/todo/feature/search/domain/port/`,
   and `IndexedRecord` — the record and the ranges the match was found at —
   lives in `feature/search/domain/`.

2. **The binding moves with it.** `core/di/SearchDiModule.kt` becomes
   `feature/search/SearchDiModule.kt`, still exporting `searchModule()`; the
   aggregator in `core/di/Modules.kt` composes it like any other feature module.

3. **The neutral vocabulary stays neutral.** `TextMatchQuery`,
   `TextMatchRange`, `SearchColumn`, `FreeTextRule`, `TextMatchPlan` and
   `SearchMode` stay in `:core-domain`'s `com.singularity.todo.core.search`.
   The FTS DAO in `:core-database` speaks them, and so does the shared text
   renderer in `core/ui/text/HighlightedText` — neither is a search feature.
   Moving them for symmetry would buy a tidy package tree at the price of a
   core-database → feature dependency, which is the same defect in the other
   direction. #3506 says as much: `TextMatchRange` is not moved merely to
   satisfy package symmetry.

4. **The move comes without a rule about packages.** The boundaries the build
   enforces are the modules' — `:core-base`, `:core-domain`, `:core-database`,
   `:mvi` and `:adr-core` — and a scan of packages is not a check of them: a
   dependency between two packages of one module is not a dependency the build
   can see, and a dependency between two modules is not a dependency a package
   scan can describe. An exception list of whole packages would exempt every
   file inside them, so it would not keep even the packages it names honest.

   The rule that would say "the core does not depend on the features" is also
   wrong as it stands: a composition root is the place where the features are
   put together, and a rule that forbids it from naming them forbids the
   application from existing. Where the real boundaries go — and whether there
   are more modules — is decided by #3505 and #3525, not here. This change adds
   no architecture test of its own.

5. **The port is one door, and the callers do not move.** The task, note and
   internal-link repositories, the related-task picker and the tests import the
   port from `feature/search/domain/port`. The wiring that puts the port into
   the graph stays in the composition root's hands: the aggregator of
   `core/di/Modules.kt` composes the feature module the way it composes every
   other one, and the application keeps its place.

6. **Nothing else moves.** No new Gradle module, no Room schema change, no FTS
   schema change, and no change to the sync format. The scoping, the order, the
   offsets and the limits are the same answers, in the same places.

7. **One answer changes, and it changes back to what the port promised.**
   `SearchTextIndexImpl.observeTasks` paired the rows of the index with the
   tasks they enrich by position — `matched.zip(tasks)`. The two flows do not
   emit in step: the enrichment also emits when a tag or a dependency changes,
   and the index says nothing then, because no row of the index moved. So an
   enrichment that arrived alone was waited for and never paired — the tag of a
   task never reached the search while the search stayed open — and the pair
   that was finally made was the new rows with the *previous* tasks, so the
   record that was drawn was the record the index had already replaced.

   The rows of the index and the tasks they enrich are now read **once**: the
   statement that reads a row reads the offsets with it, so the text of the
   record and the positions in it are one answer. A task edited between two
   reads can no longer be published with the positions of the text it had
   before the edit — the pairs are made in one read, and the pairs of an earlier
   generation never meet the text of a later one.

   The tags and the edges live in other tables, and the index says nothing when
   they change: the enrichment is a flow of its own, and the record is enriched
   again when it emits — which is how the tag of a task reaches the search while
   the search stays open. The reading of the tags and of the two projections of
   the dependency edges is `TaskExtras` in `feature/tasks`, and both readers use
   it: a task found by the search carries the same tags and the same edges as a
   task found by the repository.

   This is the port's own promise made true — "the records it returns are the
   records the repositories return" — not a new contract. It was found while
   reviewing this change; it is fixed here because the implementation is a file
   this change already touches, and the test file this change adds is the one
   that pins it.

8. **The gate is invalidated by what it reads.** The test tasks are handed the
   roots of the other modules — `:core-domain`'s `commonMain`,
   `:core-database`'s `commonMain`, `:mvi`'s `commonMain` and `:adr-core`'s
   `commonMain` — and every one of those roots has to be declared as a task
   input. A root that is read but not declared invalidates nothing: the task
   goes UP-TO-DATE and re-reports the previous run's verdict about files it
   never re-read. The roots are named, not the repository: one directory each,
   with the module it belongs to.

   The gate that enforces this — `scripts/check-test-task-inputs.py` — read the
   roots by a pattern that matched `layout.projectDirectory` *inside*
   `rootProject.layout.projectDirectory`, so every repo-relative root resolved
   as if it were module-relative and was skipped as "inside the module". The
   pattern now prefers the repo-relative base, and the gate checks twice as
   many roots as it did (seven of fourteen at the time of writing). That fix is
   #2389, and it is independent of the move: it is about the roots the build
   hands over, not about who owns the search contract.

## Rationale

The contract is the vocabulary. A package that publishes `Task` is a package
that has taken on the questions of a feature — and it cannot answer them, because
the models and the rules that make them meaningful live elsewhere. The
implementation was already in the feature; only the name of the door was in the
core.

What keeps the move from being a rename is the shape of the build, not a scan
of the packages: a port that lives in the feature is imported by the feature's
own code, and the modules the build already has — `:core-domain`,
`:core-database`, `:mvi` — are the boundaries it can actually enforce. A rule
over packages would have been a rule about a tree the build does not compile as
a unit, and its exceptions would have been exemptions of whole subtrees.

The pairing of a record with its positions is the same kind of promise. A
position is a place in a text, and it means nothing without the text it was
measured in: a search that highlights the word has to be told where the word
is *in the text it is drawing*. Reading the rows once makes the promise
structural rather than careful — there is no second read to be out of step —
and the enrichment of the tags and the edges stays live, because it is a flow of
its own and not a second read of the index.

## Consequences

- The consumers — the task, note and internal-link repositories, the related-task
  picker, and the tests — import the port from `feature/search/domain/port`.
- Nothing in this change forbids a core package from publishing a feature model.
  The rule that would say so is not here: the boundaries of the modules are
  decided by #3505 and #3525, and a package scan cannot check them.
- The FTS DAO still speaks `TextMatchQuery` and returns rows, and it still knows
  nothing about the features' models — the boundary below the port stays where
  it was.
- The enrichment of a record reaches the search while the search stays open,
  and the text of a record and the positions in it are one answer. Both were
  broken by a pairing of two readings; both hold now, and the tests in
  `SearchTextIndexImplTest` say so — over a real SQLite, because the tokenizer,
  the order and the offsets are the index's own answers.
- `core/ui/components/ContentStateMapper.kt` is gone. It had no caller
  anywhere — every screen owns a private `toContentState()` of its own — so it
  was deleted rather than kept as dead code.

## Links

- Issue #3506 (this change), epic #3510.
- Issue #2389 (the task-inputs gate), #3505 and #3525 (the boundaries of the
  modules).
- ADR `2026-10-21-the-index-answers-through-one-door` — the port as one door.
- ADR `2026-10-22-the-index-says-where-the-word-is` — `IndexedRecord` and the
  byte-to-character conversion of the offsets.
