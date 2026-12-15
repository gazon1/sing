---
title: "The delete counts the queue where the delete happens"
date: 2026-12-14
status: accepted
tags: [profiles, sync, safety, database]
issue: "#2685"
---

# The delete counts the queue where the delete happens

## Context

Deleting a profile that still holds changes the server has not seen stops at a
warning: the queue is counted, the user is told how many changes are at stake,
and the user decides.

The count was made once, when the delete was requested, and the number was
carried in the warning. Between that count and the delete there was a window,
and the window was the danger: a change queued while the warning stood — or
while the user was reading it — was deleted with the profile, and nobody had
been warned about it. The warning named two changes, the profile went with
three, and the third was the user's work.

A second count at confirmation time does not close that window. It moves it:
now the window is between the second count and the delete. And a count that is
read in the ViewModel and a delete that happens later are two moments, whatever
the ViewModel does in between.

## Idea

The count and the delete are one step. The queue is counted where the profile
is deleted, in the same transaction, and a queue that does not hold what the
user was shown is reported instead of acted upon.

## Decision

**The repository counts the queue inside the delete's transaction.**

- `ProfileRepository.deleteWithUnsentChanges(profileId, expectedUnsentChanges)`
  counts the queue and deletes the profile in **one** write transaction, and
  answers with `ProfileDeleteOutcome`: `Deleted`, or
  `UnsentChangesChanged(count)` — the profile is still there, and the count is
  the number the caller has to warn about.
- The plain `delete(id)` is the safe default: it expects an empty queue and
  fails when the queue is not empty. A profile with unsent work is not deleted
  behind the user's back by an intent that says only "delete".
- The ViewModel re-counts at confirmation, so a warning that is stale is not a
  permission: the profile stays and a **new** warning names the number that is
  actually at stake. A queue that emptied in the meantime needs no warning.
- A queue that cannot be counted stops the delete — in the ViewModel and in the
  repository alike. Zero is a claim; a queue that could not be read makes no
  claim.
- The transaction serializes the delete against the writes that queue changes:
  they are writes to the same database, so a change committed before the
  transaction reads the queue is counted by it, and a change that is committed
  after it belongs to a profile that is already gone.
- The delete answers with **three** outcomes, because two failures that look alike
  mean opposite things: `Deleted` (the transaction committed and everything that
  waits for it went through), `UnsentChangesChanged(count)` (the queue moved, the
  profile stays), and `DeletedWithPendingCleanup(failure)` - the transaction
  **committed**, the profile is gone, and the work that waits for the commit is
  still owed. The last one is not a failed delete: reporting it as one would tell
  the user their profile is still there and invite a second destructive run over
  content that is already gone.
- A profile that is **already gone** answers `Deleted` without running the
  destructive path again. A repeated request has nothing to delete and nothing to
  wipe, and a second wipe over content that is not there is how a delete turns
  into damage.

## Rationale

The alternative — counting again in the ViewModel — promises an atomicity it
does not have. Two reads and a write are three moments, and the guarantee
would rest on the read and the write being close together, which is a timing
argument rather than a property of the system. The repository already owns the
transaction seam (`UnitOfWork`), and the queue is a row in the same database as
the profile, so the check and the delete can be one transaction.

A transaction is also what makes the guarantee *testable*: the count the
repository used is the count of the database at the moment of the delete, and a
test can hold the count open and let another writer queue a change in the
window.

Adding a method to the port was the price. It is a real change to a public
contract, and it was worth it: the alternative — a repository that deletes
without checking, and a ViewModel that checks before asking — leaves the
window open for every caller that is not the ViewModel.

## Consequences

- `ProfileRepository` grew a method, and every implementation of it — the real
  one, the preview one, and the test fakes — answers it.
- The profile's content is wiped **inside** the delete's transaction now, so
  the wipe and the profile's row are one step. The attachment **files** are
  deleted after that transaction commits, not inside it: a file is not a row and
  cannot come back from a rollback, so the resetter registers the file deletion
  with the delete's own registrar and the files go when the delete commits. See
  ADR `2026-12-14-the-files-wait-for-the-commit-that-made-them-necessary`.
- The writers that hold the deleted profile's identity are refused by the
  database, not by a lock in this process: the write guard reads the profile row
  inside the writer's own transaction. See ADR
  `2026-12-14-a-writer-may-not-save-into-a-profile-that-is-gone`.
- The active profile is switched to the default **after** the transaction, not
  inside it: the switch is a DataStore write, and a store write inside a
  database transaction cannot be rolled back with it. It is the **first** work
  that waits for the commit, so the work that follows it cannot take it away.
- The switch also happens when the work **after** the commit failed, and when it
  was interrupted. A cleanup that could not delete a file does not un-delete the
  profile, and a process that keeps working as a profile the database has already
  forgotten writes into a namespace nobody holds any more. The failure is
  reported, and the profile is still switched away from.
- The full sequence is: **transaction -> commit -> post-commit operations ->
  cleanup retry**. The DraftStore and the attachment files are cleared after the
  commit; a failed file operation stays in the cleanup journal, and a later run
  finishes it. See ADR
  `2026-12-14-the-files-wait-for-the-commit-that-made-them-necessary`.
- The desktop harness binds the real `RoomUnitOfWork` instead of the
  pass-through fake, because a carrier that cannot roll back cannot say whether
  the guard holds.

## Links

- Issue #2685
- ADR `2026-12-14-a-queue-that-cannot-be-counted-is-not-an-empty-queue`
- ADR `2026-12-14-a-confirmation-answers-the-warning-on-screen`
- ADR `2026-12-14-the-files-wait-for-the-commit-that-made-them-necessary`
- ADR `2026-12-14-a-writer-may-not-save-into-a-profile-that-is-gone`
- ADR `2026-10-05-who-owns-a-row-and-the-patch-that-describes-it`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/profile/ProfileRepositoryImpl.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/profile/domain/port/ProfileRepository.kt`
