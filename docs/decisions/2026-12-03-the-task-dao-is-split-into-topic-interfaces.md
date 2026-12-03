---
title: "The task DAO stays one type, split into topic interfaces"
date: 2026-12-03
status: open
tags: [database, tasks, architecture, detekt]
issue: "#3334"
---

# The task DAO stays one type, split into topic interfaces

## Context

`TaskDao` was one interface with 71 methods in 1,080 lines, in
`core-database/src/commonMain/kotlin/com/singularity/todo/core/database/Daos.kt`.
detekt's `LargeClass` (limit 600 lines) flagged it, and `TooManyFunctions` for an
interface (limit 13) was carried in the shared baseline.

The DAO is a public seam, so the obvious fix — one DAO per topic — is not available:

- `AppDatabase.taskDao()` returns it, and DI binds it as a `single`;
- about ten production components consume it (repositories, backup, archive, search
  indexing, dependency validation, the `TaskDao.withExtras` extensions);
- `FakeTaskDao` in the test fakes implements it, and about ten test doubles
  delegate to it with `TaskDao by delegate`.

The arch gates constrain the shape of any split further:

- the gates read `Daos.kt` **by file name**, and one of them requires the file to keep
  at least ten unscoped selects, so the SQL cannot move to a new file;
- the isolation gate requires every unscoped primary-key read to have its
  owner-scoped counterpart **in the same interface**, so `watchById` / `getById` cannot
  drift away from `watchByIdForUser` / `getByIdForUser`;
- the ownership gate resolves the owning DAO **by position** — the nearest preceding
  `interface *Dao` — and the isolation gate resolves it by the nearest
  `interface` declaration, so both attributions have to keep pointing at `TaskDao`.

## Decision

`TaskDao` stays the single public `@Dao` type and keeps **no** methods of its own.
Its methods live in twelve plain interfaces — `TaskOverviewQueries`,
`TaskSingleTaskQueries`, `TaskSeriesQueries`, `TaskSubtaskQueries`,
`TaskFilterQueries`, `TaskWriteCommands`, `TaskBlockingQueries`,
`TaskTagLinkQueries`, `TaskDependencyQueries`, `TaskOutgoingLinkQueries`,
`TaskLifecycleQueries`, `TaskCrossRefObservations` — declared in the same file
*after* `TaskDao`, which inherits from them.

The rules that make this work:

- The parts are ordinary interfaces, not `@Dao` interfaces. Room 3 generates exactly
  one implementation, `TaskDao_Impl`, and implements the inherited `@Query`,
  `@Upsert` and `@Transaction` methods in it (the generated file carries all 71
  overrides, and the `@Transaction` method is wrapped in
  `performInTransactionSuspending` around the inherited default body).
- The parts are not named `*Dao` and are declared after `TaskDao` in `Daos.kt`, so
  both positional attributions of the arch gates keep resolving to `TaskDao`.
- The reads the gates pair stay together: the unscoped `watchById` and `getById`
  share `TaskSingleTaskQueries` with their owner-scoped counterparts.
- `reorderSubtasksForUser` stays in `TaskSubtaskQueries` with
  `listSubtaskIdsForUser` and `updateSubtaskSortOrderForUser`, because its
  `@Transaction` body calls both.

## Rationale

- detekt counts the lines of one declaration: the parts run from 61 to 188 lines and
  hold 2 to 10 methods each, under the 13-method interface limit. The debt is paid in
  code — no baseline entry was added, and the `TooManyFunctions:Daos.kt:TaskDao` entry
  that the old shape needed was removed from the baseline, which may shrink.
- One `@Dao` per topic would produce several Room implementations and change the
  public seam; the delegate-based test doubles would stop compiling.
- A file per topic would satisfy detekt as well, but the gates that read `Daos.kt` by
  name would silently stop reading half the SQL.

## Consequences

- `Daos.kt` keeps its name, its contents and its role as the home of the task SQL.
- `TaskDao` remains the only type consumers see: `FakeTaskDao`, the
  `FakeTaskOneShotReads` base class and the `TaskDao by delegate` doubles compile
  unchanged.
- A reader looking for a query now has to find the topic interface that holds it. The
  banner comments that already separated the sections inside `TaskDao` moved with
  their groups, so the sections survive the move.
- A future `@Dao` interface added to `Daos.kt` must keep its methods in one
  interface, or the positional attribution of the arch gates shifts.

## Links

- `core-database/src/commonMain/kotlin/com/singularity/todo/core/database/Daos.kt` —
  the split DAO and its topic interfaces.
- `docs/decisions/2026-09-27-write-layer-soundness.md` — the ownership-scoped write
  rule the mutation group implements.
- `docs/decisions/2026-10-06-a-profile-is-owned-and-an-erase-resolves-its-ids-first.md` —
  the owner-scoped erase the lifecycle group implements.
- `config/detekt/detekt.yml` — `LargeClass.allowedLines: 600` and
  `TooManyFunctions.allowedFunctionsPerInterface: 13`.
