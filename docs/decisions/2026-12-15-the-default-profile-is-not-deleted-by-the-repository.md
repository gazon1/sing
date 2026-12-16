---
title: "The default profile is not deleted by the repository"
date: 2026-12-15
status: accepted
tags: [profiles, safety, database]
issue: "#3538"
---

# The default profile is not deleted by the repository

## Context

The profile switcher hides the delete button for the default profile, and it
also hides it for the last remaining profile. The first of those two rules was
never a rule of the repository: it lived in the screen, and the screen is one
caller.

The default profile is not one profile among the others. Its scoped id is the
account id - there is no profile in front of it - so every row the account owns
lives under it. Deleting it would empty the account itself, and the process
would go on working as a namespace that no longer exists.

The repository is where the delete happens, so it is where the rule has to
live: a deep link, another feature, a test or a future screen all reach the
repository, and none of them may delete the account's own namespace.

## Idea

The delete refuses the default profile inside the transaction that owns it, and
the refusal is an ordinary failure of the operation - the same shape as the
refusal of a profile whose queue is not empty.

## Decision

**`ProfileRepositoryImpl.deleteWithUnsentChanges` refuses the default profile,
and the refusal happens before anything is wiped.**

- The check reads the profile row inside the delete's own transaction, next to
  the check of the queue and the delete itself: the row is the fact, and the
  transaction is where the fact is read.
- A profile is the default when its row says so (`is_default`) or when its id
  is the default id. Both are checked: the row is what the database believes,
  and the id is what the identity of the namespace is built from.
- The refusal is `error("Cannot delete the default profile")` inside the
  transaction. The transaction rolls back, the exception becomes a failed
  `Result`, and nothing is wiped: no rows, no files, no drafts, no queue.
- The rule about the last remaining profile stays where it was, and the
  ordinary profiles keep their behaviour.
- The screen's own guard stays. It is a second line of defence and a better
  answer to the user than a failure - but it is no longer the only one.

## Rationale

The alternative - trusting the screen - is a guarantee about the UI, not about
the data. The repository's other guard, the one about the queue, is inside the
transaction for the same reason this one is: a rule that is checked somewhere
else is a rule that a second caller walks past.

The check is inside the transaction rather than in front of it, so it cannot go
stale: the profile row is read in the same transaction that would delete it.
A named profile that was deleted a moment ago is not the default profile, and
the delete of an already-gone profile keeps its own behaviour - it is not an
error, and it does not wipe anything.

The default profile is judged by its id as well as by its row because the two
can disagree after an import or a migration, and the namespace the rest of the
app writes into is built from the id. A row that says "default" under another
id would be a different namespace; a row with the default id and a false flag
would still be the account's own namespace.

## Consequences

- A direct call to the repository cannot delete the default profile. The
  failure says what happened, and the profile and its content are untouched.
- The default profile remains writable: the guard that refuses a write into a
  profile that is gone exempts it, because the account is not a row that a
  delete removes.
- The other profiles are unaffected: a refused delete of the default profile
  wipes nothing, and the ordinary profile is still deleted.
- The screen still hides the button. The repository's refusal is the backstop
  for the callers the screen cannot see.

## Links

- PR #3538
- ADR `2026-12-14-the-delete-counts-the-queue-where-the-delete-happens`
- ADR `2026-12-14-a-writer-may-not-save-into-a-profile-that-is-gone`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/profile/ProfileRepositoryImpl.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/profile/ProfileRepositoryGuardedDeleteTest.kt`
