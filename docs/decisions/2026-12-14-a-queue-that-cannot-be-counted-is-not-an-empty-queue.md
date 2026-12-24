---
title: "A queue that cannot be counted is not an empty queue"
date: 2026-12-14
status: accepted
tags: [sync, profiles, testing, safety]
issue: "#2685"
---

# A queue that cannot be counted is not an empty queue

## Context

`SYNC-PROFILES-01` ends with a user deleting a profile that still holds
changes the server has not seen. The delete therefore asks the queue how many
of them there are and, if there are some, stops at a warning the user answers.

The count is a read of the sync outbox, scoped by the account and the profile
alike. A read can fail: the DAO may be missing from the graph, the process may
have no session to scope the count by, or the query may simply throw.

The first implementation treated a failed count as a count of zero — the
warning was skipped and the delete went ahead. The reasoning was that a
warning about an unknown number is a warning about nothing.

That reasoning is wrong about what zero means. Zero is a *claim*: it says the
profile's changes have all been sent. A queue that could not be read makes no
claim at all. Reading a failure as zero does not skip a warning about nothing —
it invents the number that says there is nothing to warn about, and the delete
then takes the profile's unsent changes with it. The scope those changes belong
to is never active again, so nothing ever sends them: the user's work is gone,
and the queue keeps rows that belong to a profile nobody can reach.

## Idea

A count that cannot be read blocks the delete and says so.

## Decision

**A failed count is a failed count, not a count of zero.**

- `ProfileRepository.unsentChangeCount(profileId)` throws when the queue cannot
  be counted — no outbox in the graph, or no current user to scope the count
  by. The signature is unchanged (`suspend fun unsentChangeCount(profileId):
  Int`); only the meaning of "cannot answer" changed, from a silent zero to a
  failure the caller can see.
- `ProfileSwitcherViewModel.delete()` counts the unsent changes first. A count
  that fails stops the delete: the profile and its content stay, and the error
  is put in the ViewModel's existing error channel, where the user sees it.
- A cancellation is not a failure. It travels on, as structured concurrency
  intends, and it never turns into a message about the user's profile.
- A cancelled count ends the request it belonged to, and the request's
  registration goes with it. A profile whose count was cancelled is not a
  profile that may not be deleted any more: the next attempt is a new attempt,
  and it runs.

The warning itself is unchanged: a count of zero deletes the profile without a
warning, a count above zero asks the user, and the user's refusal keeps the
profile and everything in it.

## Rationale

The alternative was to keep the fail-open behaviour and argue that a delete
that cannot be counted is better than a delete that never happens. It is not:
the delete is the user's explicit request, and refusing it is a small cost —
the profile is still there, and the user can try again once the queue can be
read. The fail-open alternative costs the user their unsent work, silently and
irreversibly, in exchange for nothing they asked for.

The other alternative was to keep the repository's zero and let the *caller*
distinguish "zero" from "unknown" — a nullable count, or a sealed result. That
puts the distinction in every caller's hands, and a caller that forgets to check
it is back to deleting on a number nobody produced. The repository is the only
place that knows whether the number is a measurement or an absence, so the
distinction is made there.

## Consequences

- The repository's contract on a missing collaborator changed: it used to
  answer zero, and it now fails. Every caller is the delete path, and it
  handles the failure. A preview or test implementation keeps its own,
  explicitly defined semantics — a fake that cannot count is not production
  behaviour.
- The error is visible to the user instead of the delete happening quietly.
  The ViewModel's error channel already existed; the count failure now uses
  it, and the profile survives.
- The ViewModel holds a registration per delete in flight, and the
  registration follows the operation: it is held while the queue is counted,
  while the user is asked, and while the profile is deleted. A cancelled count
  releases it, so a cancellation cannot leave the profile blocked for good.
- The tests that pin this are behavioural: a repository whose queue throws
  keeps the profile, and the ViewModel reports the failure instead of
  deleting.

## Links

- Issue #2685
- ADR `2026-12-14-the-profile-record-does-not-travel-yet`
- ADR `2026-10-29-two-instance-desktop-sync-harness`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/profile/ProfileSwitcherViewModel.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/profile/ProfileRepositoryImpl.kt`
