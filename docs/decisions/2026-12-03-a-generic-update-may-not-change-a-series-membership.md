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

The first repair of the decision closed the two generic updates of a *single*
row. Three more ways around it stayed open, and a row that took any of them
reached the database in a state the series cannot explain:

- the repeat rule of a member could be changed through the generic update. The
  rule of a series is shared by its members, so a row that changed its own rule
  left the series saying one thing and the row saying another;
- the batch update — `updateAll` — wrote the rows the caller handed over
  without reading them, so the guard of the single-row update did not hold it
  either;
- a remote sync event that took a row out of its series was applied as it
  arrived. The series kept its other member, and a series of one appeared;
- a backup restore that keeps the rows the account already holds filtered the
  rows of a snapshot one by one, so a series could be restored with a single
  member out of it, or a member could be kept while the rest of its series was
  restored around it.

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

The repeat rule of a series is shared by its members, and the generic update
holds to that as well:

- `TaskSeriesDecisions.requireSeriesRuleUnchanged(before, after)` states the
  rule: the `recurrence` of the row before the write and the `recurrence` of the
  row after it must be the same. The production writer and the test fake both
  call it.
- The write of a whole row and the read-modify-write both call it, so a generic
  update cannot change the rule of a row — and therefore cannot change the rule
  of the series the row belongs to.
- The batch update holds to it too: the rows it writes are read inside the
  transaction that writes them, and each of them is compared with the row the
  database holds before anything is written.
- The legitimate change of the rule of a series goes through the series code:
  `TaskSeries.updateTaskOrSeries`, which spreads the new rule to the members of
  the series.

Two paths write rows without the local writers, and each of them now holds a
rule of its own:

- `TaskRepository.upsert(TaskDocument)` applies a row that arrived from a remote
  sync event, with the membership the remote holds. A row that was created
  remotely inside a series arrives that way, and a local guard would refuse it.
  But a remote *change* of a membership — a detach on another device — used to
  leave the other member of the series behind, and a series of one appeared.
  The upsert now reconciles the series the row left: when the row is the last
  member of its series, that member leaves the series as well.
- The backup restore writes the rows of a snapshot through the DAO, so a restored
  series is the series the snapshot held. The restore that *keeps* the rows the
  account already holds now keeps a series as a whole: a series the account
  already holds a member of is left untouched, and the members of that series
  that the snapshot holds but the account does not are neither restored nor
  counted as kept. That decision is taken once, before the restore writes
  anything, and every payload of the chain obeys it — see
  `docs/decisions/2026-12-04-a-restore-keeps-a-series-through-the-whole-chain.md`.

## What this decision does not cover

The local writers of a task row are the ones this decision holds. Two paths write
rows without them, and they are separate contracts on purpose:

- `TaskRepository.upsert(TaskDocument)` applies a row that arrived from a remote
  sync event, with the membership the remote holds. A row that was created
  remotely inside a series arrives that way, and a local guard would refuse it.
  How a remote *change* of a membership — a merge on another device, or a
  membership that arrives before the series it belongs to — is represented and
  applied locally is not decided here.
- The backup restore writes the rows of a snapshot through the DAO, so a restored
  series is the series the snapshot held. The unit that the "keep the rows the
  account has" restore keeps is the *row* for the rows that hang off a task —
  the tags and the dependencies — see
  `docs/decisions/2026-11-04-a-restore-can-keep-the-rows-the-account-has.md`.
  For the membership of a series the unit is the *series*: a series is a whole
  or it is not kept at all.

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
- The batch update reads the rows it writes before it writes them, where it wrote
  what the caller handed over. One read more per batch.
- A caller that changed the rule of a row through the generic update now gets a
  failure. The operation that may do it is the series operation.
- A remote sync event that empties a series now takes the last member with it.
  The series of one the database cannot explain does not appear.
- A restore that keeps the rows the account has now keeps a series whole or not
  at all, so a member that was kept is never left without its series.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/logic/TaskSeriesDecisions.kt` —
  `requireMembershipUnchanged`, `requireSeriesRuleUnchanged` and
  `requirePlannedDetach`, next to the detach and merge rules.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/data/TaskWriterRepositoryImpl.kt` —
  the guard in `updateWith`, the guarded whole-row write and the
  `startRecurringSeries` write.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/data/TaskRepositoryImpl.kt` —
  the whole-row update, the guarded batch update, the planned detach and the
  repair of the series a remote row left behind.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupKeptRows.kt` —
  the restore that keeps the rows the account has, with the series kept whole.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/port/TaskRepository.kt` —
  the contract, including what `update` and `updateWith` may not do.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/usecase/MaterializeRecurringSeriesUseCase.kt` —
  the start of a recurring series and the rows that leave one.
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/tasks/TaskRepositoryContractTest.kt` —
  the contract both implementations are held to.
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/tasks/TaskSeriesMembershipContractTest.kt` —
  the membership contract, run against both implementations.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupKeepExistingChainTest.kt` —
  the restore that keeps a series, through the whole chain of the archive.
- `docs/decisions/2026-12-04-a-restore-keeps-a-series-through-the-whole-chain.md` —
  the restore that keeps a series keeps it through the whole chain.
- `docs/decisions/2026-12-02-the-repository-transaction-owns-the-task-write.md` —
  the transaction the read and the write share.
