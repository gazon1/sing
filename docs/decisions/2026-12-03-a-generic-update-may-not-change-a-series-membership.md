---
title: "A generic task update may not change the series membership of the row"
date: 2026-12-03
status: open
tags: [tasks, series, repository, architecture]
issue: "#3334"
---

# A generic task update may not change the series membership of the row

## Context

`TaskRepository.updateWith` is the read-modify-write boundary of a task row: the
row is read inside the transaction that writes it, the caller's transform is
applied to what was read, and the result is written back.

The transform was free to change the `seriesId` of the row. Nothing stopped it,
and the series operations that *do* decide on membership — the detach, the
adoption, the merge — were not consulted:

- a row that left a series of two through `updateWith` left the other member
  behind — a series of one that the database cannot explain;
- a row that moved into another series joined it without the series being read,
  so the members of that series were never realigned and the two rows of the
  same work said different things;
- the write reported success, and the series said something the caller never
  decided.

The one legitimate membership change of this shape — a standalone row that gets
a rule and becomes the first member of a new series — went through
`MaterializeRecurringSeriesUseCase.startSeries`, which used the generic update to
set the `seriesId` and the rule in one step.

## Decision

The generic update edits a row; it does not move the row between series.

- `TaskSeriesDecisions.requireMembershipUnchanged(before, after)` states the rule
  in one place: the `seriesId` of the row before the write and the `seriesId` of
  the row after it must be the same. The production writer and the test fake both
  call it, so a rule checked in one of them and not in the other cannot exist.
- `TaskWriterRepositoryImpl.updateWith` refuses a transform that breaks the rule,
  and the refusal is the write: the transaction rolls back and nothing is written.
- The legitimate start of a recurring series becomes an operation of its own:
  `TaskRepository.startRecurringSeries(taskId, seriesId, rule)`. The row is read
  inside the transaction that writes it, a row that already carries a series id is
  refused, and the row gains the series id and the rule together.
- `MaterializeRecurringSeriesUseCase.startSeries` calls that operation instead of
  the generic update.

The other membership operations keep their own decisions: `detachFromSeries`,
`adoptIntoSeries` and `mergeSeries` are where a series is read as a whole and the
membership is decided.

## Rationale

- The rule lives in the domain, not in one writer: the fake the tests run against
  and the production repository answer the same question the same way. A rule
  checked in one of them and not in the other is a rule the tests do not hold the
  production code to.
- A separate operation, rather than a flag on the generic update, keeps the two
  shapes apart: the generic update stays "edit this row", and the start of a
  series stays "this row becomes a series" — a statement about the series, made
  by the series code, that reads the row inside the transaction.
- The start of a recurring series needed the row to gain a series id *and* the
  rule in one write. A separate operation keeps that in one transaction without
  teaching the generic update about series.
- The refusal is cheap to check and impossible to get wrong: one comparison of two
  ids, before anything is written.

## Consequences

- A caller that wanted to move a row between series through `updateWith` now gets
  a failure. The operations that may do it are the series operations, and the
  start of a recurring series is one of them now.
- `TaskRepository` gained a method, so every implementation of the port answers it:
  the production repository and the fake.
- The contract test that runs against both implementations — the Room-backed one
  and the fake — pins the refusal and the start, so the two cannot drift apart.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/logic/TaskSeriesDecisions.kt` —
  `requireMembershipUnchanged`, next to the detach and merge rules.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/data/TaskWriterRepositoryImpl.kt` —
  the guard in `updateWith` and the `startRecurringSeries` write.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/port/TaskRepository.kt` —
  the contract, including what `updateWith` may not do.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/usecase/MaterializeRecurringSeriesUseCase.kt` —
  the start of a recurring series.
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/tasks/TaskRepositoryContractTest.kt` —
  the contract both implementations are held to.
- `docs/decisions/2026-12-02-the-repository-transaction-owns-the-task-write.md` —
  the transaction the read and the write share.
