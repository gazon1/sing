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

The whole-row `update(item)` had the same hole and was not even read first: it
wrote the row the caller held, so a caller that took a member out of a series
and left it there wrote a series of one without ever deciding it. The first
repair of this decision closed the `updateWith` half and left the whole-row
half open — a hole the materialisation needed: it wrote the rows that leave a
series through the generic update, because there was no operation of its own
for that.

The one legitimate membership change of this shape — a standalone row that gets
a rule and becomes the first member of a new series — went through
`MaterializeRecurringSeriesUseCase.startSeries`, which used the generic update to
set the `seriesId` and the rule in one step.

## Decision

The generic update edits a row; it does not move the row between series. Both
generic updates — the read-modify-write and the whole-row one — hold to it.

- `TaskSeriesDecisions.requireMembershipUnchanged(before, after)` states the rule
  in one place: the `seriesId` of the row before the write and the `seriesId` of
  the row after it must be the same. The production writer and the test fake both
  call it, so a rule checked in one of them and not in the other cannot exist.
- `TaskWriterRepositoryImpl.updateWith` refuses a transform that breaks the rule,
  and the refusal is the write: the transaction rolls back and nothing is written.
- `TaskWriterRepositoryImpl.writeWholeRow` is the whole-row write of the generic
  update, and it refuses a row whose membership differs from the row the database
  holds. The row is read inside the transaction that writes it, so the comparison
  is against the row as it stands *now*.
- The legitimate start of a recurring series becomes an operation of its own:
  `TaskRepository.startRecurringSeries(taskId, seriesId, rule)`. The row is read
  inside the transaction that writes it, a row that already carries a series id is
  refused, and the row gains the series id and the rule together.
- `MaterializeRecurringSeriesUseCase.startSeries` calls that operation instead of
  the generic update.

The rows that leave a series are a membership change too, and they get an
operation of their own:

- `TaskRepository.detachRowsFromSeries(seriesId, rowIds)` takes the rows the
  materialisation lets go — the row that falls out of the window and the row the
  ceiling rotates out. The rows are read inside the transaction that writes them,
  and the write is *derived* from the row the database holds: the caller names
  the rows, the repository decides what they become. The caller cannot smuggle a
  change of the work into a detach — the title, the project, the tags and the
  occurrence stay what the database holds, and only the membership and the repeat
  rule go.
- `TaskSeriesDecisions.requirePlannedDetach(seriesId, before, after)` holds that
  detach to the rule the user-driven detach holds to: a row that is not in the
  series is refused, and a row that leaves it keeps the work it had.
- `MaterializeRecurringSeriesUseCase` writes the rows that leave through that
  operation instead of through the generic update.

The other membership operations keep their own decisions: `detachFromSeries`,
`adoptIntoSeries` and `mergeSeries` are where a series is read as a whole and the
membership is decided.

## What this decision does not cover

The local writers of a task row are the ones this decision holds. Two paths write
rows without them, and they are separate contracts on purpose:

- `TaskRepository.upsert(TaskDocument)` applies a row that arrived from a remote
  sync event, with the membership the remote holds. A row that was created
  remotely inside a series arrives that way, and a local guard would refuse it.
  How a remote *change* of a membership — a detach or a merge on another device —
  is represented and applied locally is not decided here.
- The backup restore writes the rows of a snapshot through the DAO, so a restored
  series is the series the snapshot held.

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
- The rows that leave a series are written as whole rows, and the operation derives
  them from the row the database holds rather than from what the caller handed
  over. The caller says *which* rows leave; it does not get to say what they
  become. A materialisation that decided the work of the row it detaches would be
  an edit smuggled into an operation whose name says the membership changes.
- The refusal is cheap to check and impossible to get wrong: one comparison of two
  ids, before anything is written.

## Consequences

- A caller that wanted to move a row between series through `update` or
  `updateWith` now gets a failure. The operations that may do it are the series
  operations, and the start of a recurring series and the planned detach are two of
  them now.
- `TaskRepository` gained a method, so every implementation of the port answers it:
  the production repository and the fake.
- The contract test that runs against both implementations — the Room-backed one
  and the fake — pins the refusal, the planned detach and the start, so the two
  cannot drift apart.
- The whole-row update reads the row it writes before it writes it, where it only
  checked that the row was there. One read more per write.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/logic/TaskSeriesDecisions.kt` —
  `requireMembershipUnchanged` and `requirePlannedDetach`, next to the detach and
  merge rules.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/data/TaskWriterRepositoryImpl.kt` —
  the guard in `updateWith`, the guarded whole-row write and the
  `startRecurringSeries` write.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/data/TaskRepositoryImpl.kt` —
  the whole-row update and the planned detach.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/port/TaskRepository.kt` —
  the contract, including what `update` and `updateWith` may not do.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/usecase/MaterializeRecurringSeriesUseCase.kt` —
  the start of a recurring series and the rows that leave one.
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/tasks/TaskRepositoryContractTest.kt` —
  the contract both implementations are held to.
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/tasks/TaskSeriesMembershipContractTest.kt` —
  the membership contract, run against both implementations.
- `docs/decisions/2026-12-02-the-repository-transaction-owns-the-task-write.md` —
  the transaction the read and the write share.
