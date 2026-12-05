---
title: "The restore runs in one transaction, and the caller says which one"
date: 2026-12-05
status: open
tags: [backup, transactions, architecture]
issue: "#3334"
---

# The restore runs in one transaction, and the caller says which one

## Context

`BackupImporter` restores an archive: a base and the changes that follow it,
applied in order, in one transaction. The promise is the account's: either
the snapshot and the changes together land, or the account stays as it was.

The importer did not promise that unconditionally. It took the database as an
optional parameter and decided for itself whether to open a transaction:

```kotlin
private val database: AppDatabase? = null

private suspend fun <T> runTransaction(block: suspend () -> T): T =
    if (database != null) database.withWriteTransaction { block() } else block()
```

Production passes the database, so the production restore had a transaction.
But the *constructor* allowed an importer without one, and every test that
built an importer without a database was running a restore that applied half
a chain and stopped - a state no production path can reach and no test
asserted against. The atomicity of a restore was a property of how the
object happened to be built rather than a property of the restore.

The chain made this worse. A base alone is a snapshot: applying it twice is
harmless. A base plus changes is a story, and a story that stops half way
through leaves the account with a base and none of the changes - the rows
are there and the removals are not, or the removals are there and the rows
are not.

## Decision

The transaction is a parameter, and there is no way to leave it out.

- `BackupImporter` takes a `UnitOfWork` instead of a nullable `AppDatabase`.
  The interface is the transaction boundary the project already has
  (`core-database`, with `RoomUnitOfWork` over Room and `FakeUnitOfWork` for
  the tests that do not need one), so the importer asks for a transaction
  instead of deciding whether to have one.
- The production graph binds `RoomUnitOfWork`, so the production restore is
  one transaction as before. The tests that use a real database bind
  `RoomUnitOfWork` too, and the tests that do not bind `FakeUnitOfWork` and
  say so.
- The files of the attachments are the one thing the rollback does not reach.
  A restore that wrote a file and then failed leaves the file behind, and a
  file that nothing points at is an orphan. So the importer knows which files
  it is about to write, and a failed restore gives back the files that were
  not there before it. A file that was already there belongs to the account:
  the restore takes a copy of it before it writes over it, and puts the copy
  back when the restore does not land. The file the account had is the
  account's, and the archive's version of it does not replace it.
- The compensation does not wait for a failure to be reported. It runs in a
  `finally` under `NonCancellable`, around the whole transaction: a restore
  that is cancelled, and a transaction whose commit fails, are paths the
  files are given back on too. A cancelled coroutine is not a failed one,
  and a change that writes several files writes all of them or none of them.
- A copy belongs to one restore, and its path says so: the path carries the
  name of the restore that took it. Two restores of the same attachment used
  to share one copy path, and the first one to finish took away the copy the
  second one was about to put back - the account lost a file it still had.
- A copy is written in pieces, and a copy that fails halfway is taken away.
  A half file is not a file anybody can use: it is a fragment of the account
  that nothing points at and nothing will clean up. A destination that was
  there before the copy is left alone - the copy did not make that file.
- The planning of the copies is itself compensated: it runs in a `finally`
  under `NonCancellable` as well, so a planning that fails or is cancelled
  gives back the copies it had already taken. Those copies are the only copy
  of a file the account had; leaving them behind would lose the file.

## Rationale

- A restore that can lose its atomicity is a restore nobody can reason about.
  Making the boundary a parameter removes the question "did this caller get
  a transaction?" from every call site.
- The abstraction is the one the project already has. Inventing a second
  transaction manager for the importer would have been a second answer to a
  question with one answer, and the review named that as the thing not to
  do.
- The rollback is now proved, not assumed. The test injects a failure where
  a real restore fails - a note that points at a project the archive does
  not carry - and checks what is left: no row of the base, no row of the
  changes, no link, no removal, and no file.
- The files are handled separately on purpose. SQLite rolls back the rows;
  it does not roll back the disk. A restore that claims atomicity and leaves
  orphans behind is half atomic, and the half is the part that fills up the
  device.
- The compensation sits where it runs on both paths, not in the branch that
  handles a failure. A cancellation is not a failure the restore can report,
  and a commit that did not make it happens outside the code that applies the
  chain - so both are covered by a `finally` that does not need the coroutine
  to be alive.
- A copy is identified by the restore that took it, not by the file it is a
  copy of. Ownership is what the copy is for: the copy is the account's file,
  held aside until the restore lands, and a restore may only take away its
  own.
- The half file is taken away by the copy itself rather than by a sweep
  later. A sweep is a promise about the future; the copy knows whether the
  destination was there before it, and that is the whole of what has to be
  kept.

## Consequences

- Every importer says which transaction it runs in. There is no importer
  without one.
- The tests that restore into a real database now restore in a transaction,
  the way production does. A test that asserted a half-applied state would
  have failed before and passes now - the state it asserted was a state the
  production code could not produce.
- The rollback of a chain is covered: a failure in a middle change takes the
  base and the changes before it with it, and a failure in the last change
  takes the whole chain.
- The files a failed restore wrote are given back, and a file the account
  already had is put back the way it was.
- A cancelled restore gives the files back as well: the compensation runs
  under `NonCancellable`, so it does not need the coroutine to be alive.
- Two restores of the same attachment no longer share a copy, and a copy that
  fails halfway leaves nothing behind. A planning that fails or is cancelled
  gives the copies it took back.
- The compensation does not cover the process dying: a restore that is killed
  outright leaves the copies it took on the disk, because no code of the
  restore gets to run. That is a deliberate limit - the copies are named after
  the restore that took them, so what is left behind is identifiable - and not
  something this decision claims to solve.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupImporter.kt` —
  the transaction as a parameter, and the cleanup of the files a failed
  restore wrote.
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/database/UnitOfWork.kt` —
  the transaction boundary, and its Room implementation.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/attachments/AttachmentStorage.kt` —
  `localPathFor`, the path a file is written to, and `copyFile` and `moveFile`,
  the copy and the rename the compensation is made of.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/RestoreAttachmentPlan.kt` —
  the files a restore is about to write, and the copies of the ones the
  account already has.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupRestoreRollbackTest.kt` —
  the rollback of a chain, and the files a failed restore gave back.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/RestoreAttachmentPlanTest.kt` —
  the copies of two restores, the copy that fails halfway, and the planning
  that gives its copies back.
- `docs/decisions/2026-12-04-a-restore-keeps-a-series-through-the-whole-chain.md` —
  the chain the transaction carries, and what it keeps.
