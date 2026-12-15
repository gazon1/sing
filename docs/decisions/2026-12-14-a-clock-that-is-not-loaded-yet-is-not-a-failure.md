---
title: "A clock that is not loaded yet is not a failure"
date: 2026-12-14
status: accepted
tags: [sync, testing, safety]
issue: "#2568"
---

# A clock that is not loaded yet is not a failure

## Context

The hybrid logical clock is minted by a factory that loads two things in the
background when it is constructed: the device's node id, and the clock the
device stored the last time. The minters - `tick()` for a local change, `tock()`
for a received one - are plain functions, callable from any thread, and they
read those two values without waiting.

A caller that reached a minter before the loads were done got
`IllegalStateException("This job has not completed yet")`. The class doc
claimed `Deferred.getCompleted` blocks; it does not - it throws when the
deferred is still pending, and the message names neither what was missing nor
what to do about it.

The failure was not cosmetic. A pull on a freshly started instance merges the
remote clock into the local one before the stored clock is loaded, the merge
throws, the pull fails - and the event the pull was carrying is never applied,
so the row it belonged to never arrives. The desktop carrier that proves a
change pushed on one instance lands in the other instance's rows failed on about
one round in twenty, and passed on the next run: a race, wearing the coat of a
defect in the carrier.

## Idea

A value that is still being loaded is not an error. The caller that can wait,
waits; the caller that cannot is told what was missing.

## Decision

**The suspending callers ask for readiness before they mint.**

- `HlcFactory.awaitReady()` waits for the node id and the stored clock. After it
  returns, both deferreds stay completed for the life of the factory, so the
  non-suspending reads cannot race any more.
- The pull phase waits for readiness before it merges a remote clock, and the
  patch builder waits for it before it mints a local one. Those are the two
  places a clock is minted.
- A load that **failed** is not waited out: the cause travels on, so a device
  that cannot read its node id fails loudly and says why. The rule from
  `2026-12-14-a-queue-that-cannot-be-counted-is-not-an-empty-queue` holds here
  too - a failure is not a value, and a value that cannot be produced is not
  zero.
- A minter that is reached without the readiness says what was missing: "the
  node id is not loaded yet". The deferred's own complaint is gone, because a
  message that names neither the missing thing nor the way out of it sends the
  reader looking in the wrong place.

## Rationale

The alternative was to make the minters suspend. They are called from a
non-suspending patch builder's lambda, from `batched`, and from plain threads
in the concurrency test - making them suspend would have made every caller
suspend, for a guarantee that only two call sites actually need.

The alternative to waiting at all was a placeholder: a clock minted with a
fake node id until the real one arrives. That is what the factory's own doc
rejects, and rightly: two devices that both fell back to a placeholder would
mint byte-identical clocks for concurrent edits, and the collision would decide
real data at the server, silently.

Waiting is also the honest answer to what the failure actually was. The pull
did not fail because the clock was wrong or the network was down; it failed
because it was early. A caller that is early waits.

## Consequences

- `HlcFactory` grew a suspending method, and the two places that mint a clock
  call it. A future minter that forgets to wait gets a failure that names the
  missing thing - the failure is loud, but it is a failure about the code and
  not about the database.
- The stored clock's load is a DataStore read, and a pull that arrives before it
  is done now waits for it. On a cold start that is the price of the first
  pull's correctness.
- The desktop carrier that failed about one round in twenty now waits instead
  of failing: 120 rounds of the two-instance carrier pass where 6 of them used
  to fail.

## Links

- Issue #2568
- ADR `2026-12-14-a-queue-that-cannot-be-counted-is-not-an-empty-queue`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/HlcFactory.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PullPhase.kt`
