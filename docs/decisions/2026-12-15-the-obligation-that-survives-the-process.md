---
title: "The obligation that survives the process"
date: 2026-12-15
status: accepted
tags: [profiles, safety, database, drafts]
issue: "#3538"
---

# The obligation that survives the process

## Context

Deleting a profile is two things. The first is the rows: they go in a
transaction, and a rollback brings them back. The second is the work that
waits for those rows to be gone - the attachment files and the editor drafts.
That work lives outside the database, so a rollback cannot undo it, and it may
only run after the commit that made it necessary.

The attachment files have a journal of their own: the cleanup table, keyed by
the path that is still owed. The drafts had none. The clear was a callback
held in memory, registered with the transaction and run after it - and a
process that died between the commit and the callback took the callback with
it. The drafts of a deleted profile stayed in the settings store for ever, and
no run could tell that they were owed.

## Idea

The obligation to clear the drafts becomes a row, written in the same
transaction as the delete. The work after the commit pays it and removes the
row; a process that dies before the work leaves the row, and the next start
finishes what the dead process owed.

## Decision

**The obligation to clear the drafts is a row in the database, written inside
the transaction that deletes the profile and paid after the commit.**

- `profile_cleanup_obligation` holds one row per obligation: its identity, what
  it is about (`drafts`), whose drafts it clears, its state, and when it was
  written. The identity is derived from the kind and the profile, so a repeated
  wipe of the same profile writes the same row instead of a second one.
- The row is written in the transaction that owns the wipe. A rollback takes it
  back with everything else; a commit cannot lose it.
- The work that waits for the commit clears the drafts and *then* removes the
  row. A failure of the clear leaves the row standing, so the obligation is
  still owed and the next run keeps it.
- The row is removed only when the work is done, so a retry is safe: clearing
  the drafts of a profile that has none is a no-op, and the clear reaches the
  prefixes of one profile and nobody else's.
- `ProfileContentResetCoordinator.resumePendingObligations` pays what it finds.
  Every obligation is independent: one that fails does not stop the others,
  and the failure is reported after the work that could be done was done.
- `ProfileCleanupRecovery` runs that at the start of the application. Both
  entry points start it - Android in `SingularityApp.onCreate`, Desktop in
  `main.kt` - against the same common class, so the two platforms cannot drift.
- The attachment cleanup is unchanged. It already had a journal and it keeps
  it; the two journals answer the same question for two different kinds of
  work.

## Rationale

The alternative - a retry that runs the cleanup again from a profile list, or a
startup sweep that guesses which profiles were deleted - has no way to know
that a delete happened. The drafts are the only trace of it, and they are the
thing that has to go. A row that says "this cleanup is owed" is the trace.

The obligation is a row rather than a callback because the callback is exactly
what the process takes with it when it dies. The same reasoning that gave the
attachment files their cleanup table gives the drafts their journal: the work
that cannot be undone by a rollback needs a record that a rollback cannot take
away.

Room and DataStore are not put into one transaction. They cannot be, and the
attempt would be a lie in both directions: a transaction that spanned them
would have to give up the atomicity of the rows or the durability of the
drafts. The row is the seam instead - the commit of the rows makes the
obligation true, and the work that follows pays it.

The identity of the obligation is derived, not random. A wipe that runs twice
for the same profile must not leave two rows behind, and a retry after a crash
must find the row that is already there rather than a second one it will also
have to pay.

## Consequences

- A process that dies between the commit and the cleanup leaves the drafts
  behind, and the next start clears them. The obligation is not lost with the
  process.
- A failure of the cleanup is visible: the row stays, the run reports the
  failure, and the next run tries again.
- The recovery is a start-up task, not a job. There is nothing to schedule: the
  table is almost always empty, and the work has to happen before the user
  meets the app.
- The schema grows by one table (`SCHEMA_VERSION` 59, an auto-migration). The
  table is a journal and not profile content, and the wipe inventory says so.
- The delete reports `DeletedWithPendingCleanup` when the work after the commit
  failed: the profile is gone, and the work that is still owed is still owed.
  The delete is never reported as a finished cleanup while the row stands.

## Links

- PR #3538
- ADR `2026-12-14-the-files-wait-for-the-commit-that-made-them-necessary`
- ADR `2026-12-14-attachment-cleanup-outbox`
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/wipe/ProfileCleanupObligationEntity.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/application/profile/ProfileContentResetCoordinator.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/application/profile/ProfileCleanupRecovery.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/application/profile/ProfileResetReachesTheWholeProfileTest.kt`
