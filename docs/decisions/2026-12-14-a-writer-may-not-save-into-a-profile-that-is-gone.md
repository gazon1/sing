---
title: "A writer may not save into a profile that is gone"
date: 2026-12-14
status: accepted
tags: [profiles, safety, database, sync]
issue: "#3555"
---

# A writer may not save into a profile that is gone

## Context

Deleting a profile removes its row, its content and its identity. The identity
is a `StateFlow`, and a delete - like a switch - is seen by the writers one
dispatch later. A writer that still holds the deleted profile's identity would
save its rows into a namespace that no reader holds any more and that no sync
cycle will ever push: the row is unreachable and unsent at the same time, so
the user's work is gone without a trace.

The transaction that deletes the profile does not close that window on its own.
It closes the window for the writers it serializes against - but only for the
writes that take part in it, and only for the writes that happen after it. A
writer in another graph, in another process, or one that simply did not know
about the delete walks past the delete's transaction and saves into the profile
that is gone.

## Idea

The writers ask the database whether the profile behind their identity is still
there - and they ask inside the transaction that writes the row. The delete and
the write are then two writes to one database, and the database says which of
them came first.

## Decision

**The write guard reads the profile row inside the writer's own transaction and
refuses the write when the profile is gone.**

- `CurrentUserContext.isScopeAlive(scopedUserId)` answers the question, and the
  default answer is *yes*: a context that knows nothing about profiles cannot
  know that one is gone. `ProfileAwareCurrentUser` overrides it - the default
  profile is the account's own namespace and is alive as long as the account
  is, a named profile is alive as long as its row is.
- `assertCanWrite` grew a second guard next to the cross-user one: the stamp has
  to belong to the current scope, **and** the scope has to still exist. A write
  for a scope that is gone fails with `ProfileScopeGoneException`.
- The guard is called **inside** the write transaction, next to the row write
  and the enqueue of the patch that describes it. That is what makes it a fact
  about the database rather than about the process: the profile row is read in
  the same transaction that writes the row, so the delete and the write cannot
  both be right.
- The write is refused, not redirected: the profile the caller named is not
  there, and saving under another identity would put the work somewhere the
  caller did not ask for.

## Rationale

The alternative - a process-local lock or a flag in the identity's owner - is
one process's truth. The second graph, the second window and the second process
have their own flag, and the delete in one of them says nothing to the others.
The database is the one thing all of them share, and the profile row is the
fact that says whether the profile is there.

The check inside the transaction is what makes the answer honest. A check
before the transaction opens is a moment earlier than the write, and a delete
that commits in between turns the answer into a lie - the row is written into a
profile that is gone, and the transaction that wrote it commits after the one
that removed the profile. Read and write in one transaction, and the database's
own serialization decides which of the two happened first.

Reading the profile row on every write costs a row read. That is the price of
the guarantee, and it is cheap next to the alternative: a row that nobody can
read and nobody can push.

## Consequences

- Every repository write now reads the profile row. The guard lives in
  `assertCanWrite`, which every write path already calls, so no write path had
  to be rewritten to get it - but every write path had to be checked to make
  sure it calls the guard from inside its transaction.
- A write whose scope is gone fails loudly. The caller sees
  `ProfileScopeGoneException`, and the row and the patch are not written: the
  refusal happens before either of them, in the same transaction that would
  have written them.
- The default profile is exempt in effect: its scoped id is the account id, and
  the account is not a row that a delete removes.
- Writes that do not go through `assertCanWrite` - the ones that write under a
  user id the caller names - are not covered by this decision. They are listed
  in the write-pipeline audit; the archive and restore paths are among them.
  The paths that are not covered are tracked in issue #3626: archive and restore,
  `ReminderRepositoryImpl.delete(id, userId)`, `TimeTrackingRepositoryImpl`,
  `ProposalRepositoryImpl`, and the sanctioned
  `SavedAgendaViewsRepositoryImpl.duplicateForProfile`.
- The audit that came with this decision walked every `assertCanWrite` call site
  in the project and checked the transaction boundary of each one: the guard and
  the row write it protects are in the same transaction, in every repository that
  calls it. A guard read outside the transaction it protects is a timing argument,
  and the point of the decision is that the answer comes from the database
  instead.

## Links

- Issue #3555
- ADR `2026-12-14-the-delete-counts-the-queue-where-the-delete-happens`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/repository/UserScopedWriteExt.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/profile/ProfileAwareCurrentUser.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/profile/ProfileStaleWriterGuardTest.kt`
