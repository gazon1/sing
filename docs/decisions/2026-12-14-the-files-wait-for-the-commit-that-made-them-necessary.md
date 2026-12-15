---
title: "The files wait for the commit that made them necessary"
date: 2026-12-14
status: accepted
tags: [profiles, safety, database, files]
issue: "#3527"
---

# The files wait for the commit that made them necessary

## Context

A profile reset deletes rows, and it deletes the files those rows pointed at.
The two halves are not the same kind of thing: a row comes back on a rollback, a
file does not. So a file that is deleted inside the transaction leaves a hole a
rollback cannot mend - the rows are back and the bytes are gone, and the row
points at a file that is not there any more.

The reset used to run in a transaction of its own, and the profile delete runs
in a transaction of its own. When the reset was called from inside the delete,
the reset's transaction was *nested* in the delete's - and a nested transaction
is not a commit. The reset's own commit was the delete's commit, so the files
were deleted before the delete committed, and a failure after that point rolled
the rows back and left the files gone.

## Idea

The owner of the transaction hands out a registrar: a way to say "this work may
only happen once the transaction that owns it commits". Whoever has the work -
the reset, here - registers it with the registrar it was given, and the owner
runs it after the commit. A rollback means the work never runs, which is right:
the rows it belongs to are coming back too.

## Decision

**`UnitOfWork.write` hands its block a registrar, and the work registered with it
runs after the transaction commits.**

- `UnitOfWork.writeWithAfterCommit(block)` calls the block with a registrar. The
  registrar is the way out for work that a rollback cannot undo - today, the
  deletion of an attachment file. It is a **second** method rather than a second
  parameter of `write`: a parameter would give every existing `write { }` block an
  implicit `it`, and the blocks that use `it` for something else would quietly
  change meaning.
- `RoomUnitOfWork` runs the registered work after `withWriteTransaction` returns.
  A failed transaction throws, so the work stays unregistered and never runs.
- The owner of the transaction is the one that holds the registrar that means
  "after the commit". A nested `write` gets a registrar of its own, whose work
  runs when the nested block returns - which is before the outer transaction
  commits. So a caller that wants post-commit work has to be **given** the outer
  registrar; it cannot find it by asking.
- `ContentResetter.resetContent(afterCommit)` takes that registrar. With one, the
  reset writes its rows into the caller's transaction and registers its cleanup
  with the caller's registrar. Without one, nobody owns a transaction around the
  call, so the reset opens a transaction of its own and registers the work with
  it.
- The profile delete passes its own registrar to the resetter: the files of the
  deleted attachments go when the delete commits.
- A file deletion that fails keeps its journal row, so a later run can finish
  the work. The journal is the durable half of the guarantee; the registrar is
  the timely half.
- The **editor drafts** wait for the same commit. A draft is not a row either: it
  lives in the `DataStore` the settings share a file with, and no Room
  transaction reaches it, so a rollback cannot bring it back. The reset used to
  clear the drafts inside the transaction, which meant that a rollback brought the
  profile back and left the user's unsaved text gone - the work of a delete that
  never happened. The clear of the drafts is registered with the registrar, next
  to the file deletion, and runs when the transaction that owns the wipe commits.
- The work that waits for the commit is a **set of obligations**, and one of them
  failing does not leave the others undone: the drafts still have to go when the
  attachment files could not. Every registered action runs; the first failure is
  the cause and the others hang under it as suppressed, so nothing is swallowed
  and nothing is lost.
- The set of obligations is **not cancellable**. The transaction has committed:
  there is no way back to it, and a caller that stops listening cannot un-commit
  it. So the obligations run outside the cancellation of the caller - a
  cancellation in the middle of the set would leave the rest of it unstarted,
  and the drafts have no journal to be retried from (they have one now: the
  cleanup obligation, ADR `2026-12-15-the-obligation-that-survives-the-process`).
  The cancellation is not
  lost by that: it is remembered, and it is raised again once the set is done,
  so the caller still hears that it was stopped. It stays a cancellation - it
  does not become an `AfterCommitFailure`, and an ordinary failure of the work
  does not hide it.
- The failure that ends the set **leaves it outside the protected block**. The
  set runs where the cancellation cannot reach it, but the exception it ends
  with is raised outside that block: an exception that travels through a
  coroutine boundary comes back as a copy of itself, and the copy would put a
  second `AfterCommitFailure` between the caller and the cause it has to see.
- The obligations run in the order they were registered, and the **first** one the
  profile delete registers is the switch of the active profile to the default. The
  profile is gone from the moment the transaction commits, and the work that
  follows it - the drafts, the files - may fail or be interrupted. The switch
  cannot be the thing that a later failure takes away, so it is registered before
  the wipe and it runs first. It also runs outside the cancellation of the
  caller: a caller that stops listening must not leave the process working as a
  profile the database has already forgotten.
- A failure of that work reaches the caller as `AfterCommitFailure`, which says
  what it is: **the transaction committed, and the work after it is still owed**.
  It is not a rollback - the rows are gone, not back - and a caller that reads it
  as one either retries a destructive operation that already happened or leaves
  the process working as an identity the database has already forgotten.

## Rationale

The alternatives were both worse. Deleting the files inside the transaction is
the hole this decision closes. Deleting them *after* the transaction - from the
repository, after the delete returned - would put the work outside the delete's
boundary: the delete would be over before the files it made necessary were
taken away, and a caller that saw the delete succeed could not know whether the
files were gone.

Handing the registrar down is more honest than making every caller find the
right transaction. The nested reset does not know whether it is the outermost
transaction or not, and it does not need to: the owner of the transaction says
which registrar is the one that waits for the commit.

## Consequences

- `UnitOfWork` grew a method: every implementation - the Room one, the fake, and
  the test doubles - hands a registrar to the block of `writeWithAfterCommit`. The
  fake runs the registered work right away, because it opens no transaction; the
  real one runs it after the commit.
- The reset no longer deletes files itself when it is called from inside a
  transaction: it registers the work with the registrar it was given.
- A rollback leaves the files alone and the rows come back - the two halves stay
  in step. A commit takes both.
- The work that runs after the commit is not part of the transaction: a failure
  there cannot roll the transaction back, and it is reported to the caller of
  the transaction instead. That is why the journal exists: the work that failed
  is still owed, and the journal says what.
- The fake unit of work mirrors the failure contract of the real one, because a
  double that threw the raw failure would let production code that reads the
  contract pass its tests and fail in the application.
- The sequence the profile delete now runs is: **transaction -> commit ->
  post-commit operations -> cleanup retry**. The retry is the journal: a later
  run of the reset finishes the paths the failed cleanup left behind, and a
  cleanup of a file that is already gone is safe.
- A cancellation of the caller after the commit does not un-delete the profile.
  The switch of the active profile has already run, the profile is gone from the
  database, and a repeated delete finds no profile and runs no destructive path
  over content that is not there.
- A cancellation of the caller after the commit does not skip the rest of the
  post-commit work either: the set of obligations runs to the end, and the
  cancellation is raised once it is done. The work is a debt of a transaction
  that has already committed, and a caller that goes away does not discharge it.

## Links

- Issue #3527
- ADR `2026-12-14-the-delete-counts-the-queue-where-the-delete-happens`
- ADR `2026-12-14-attachment-cleanup-outbox`
- ADR `2026-12-15-the-obligation-that-survives-the-process`
- ADR `2026-10-05-who-owns-a-row-and-the-patch-that-describes-it`
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/database/UnitOfWork.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/wipe/ContentResetter.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/application/profile/ProfileContentResetCoordinator.kt`
