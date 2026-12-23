---
title: "The account switch holds the sync cycle still"
date: 2026-12-22
status: accepted
tags: [sync, auth, database]
issue: '#3807'
---

# The account switch holds the sync cycle still

## Context

Switching accounts delivers the departing account's queued work, erases its rows and
signs the new account in. The erase rotates the owner's incarnation in the same
transaction that removes its content, and that rotation is what refuses inbound work
captured before it.

The delivery was one `syncOnce()` call. One call is not the work: a request that
arrives while a cycle is running leaves a follow-up behind it, and the requester is
answered with the cycle that was already running. So the switch was answered by a cycle
that had already begun, and the follow-up it left behind was still queued.

That follow-up then ran while — or after — the erase. A cycle that runs after the erase
captures the incarnation the erase has just rotated, so the guard that refuses work
captured before the erase does not refuse it, and the departing account's documents come
back under the session that is being replaced.

The race is between the coordinator and the erase, and the two do not know about each
other: the periodic driver, the pull-to-refresh gesture and the background job all ask
the coordinator for a cycle, and none of them is the switch.

## Idea

The coordinator is the only owner of the cycle, so the coordinator is the only place a
switch can ask for the cycle to be still. A barrier inside it can wait for the cycle
that was already running, serve the requests that were queued before it, and keep the
cycle still until the switch is over.

## Decision

`SyncCoordinator` gains a fair gate that every cycle goes through, and an account-switch
barrier that holds that gate. The barrier waits for the cycle that was already running,
bumps an epoch so that a request queued before it is served by the barrier's own cycle,
runs one final cycle under the session that is current at that moment, and holds the gate
until the operation that asked for the barrier has returned — whether it succeeded,
failed or was cancelled.

The barrier reaches the switch through one new method on the public `SyncRepository`:
`withExclusiveCycle`. The switch's delivery, sign-in and erase run inside it. The
order of those three is the switch's own decision, and it is delivery, sign-in, erase
(`2026-12-23-the-switch-signs-in-before-it-erases`). The
ordinary `request()` contract is unchanged: a request during a cycle is still answered
by that cycle, and the follow-up it leaves behind is still one follow-up.

The gate is a gate and not a flag. A request that arrives while the barrier is held
cannot start a cycle, because the cycle it would start has to take the gate first, and
the gate is taken. The barrier's wait for the running cycle is the *first* wait, because
the gate is fair — so the follow-up that the running cycle left behind is served by the
barrier's own final cycle, under the session that owns the work, rather than by a cycle
of its own after the account has gone.

## Rationale

A mutex around the switch would not work: the race is not between the switch and another
switch, it is between the switch and a cycle that any other caller can start. Only the
owner of the cycle can promise that no cycle runs between the delivery and the erase.

The status of the engine is not a lock either. It is a report of what the last cycle
did, and the engine resets it between its push and its pull phase — a caller arriving in
that window sees `Idle` and starts a second cycle. That is the mistake the coordinator's
single consumer was introduced to remove, and reading the status as a guard would
reintroduce it.

The final cycle runs in the coordinator's own scope, so it runs the way every other cycle
runs. A cancelled switch cancels that cycle and waits for it to stop before the gate is
released: a cycle that is still running while the account is erased is the race the
barrier exists to close.

## Consequences

The switch now owns the cycle for the length of the switch, and every other caller of a
cycle waits for it. That is the point: the alternative is a cycle that undoes the erase.

The public `SyncRepository` contract has one more method. It is the seam between the
auth feature and the sync layer, and the switch spans the delivery, the erase and the
sign-in — there is no narrower place for this to live.

The incarnation guard is unchanged and still refuses a pull that captured the identity
before the erase. The barrier closes the other door: a cycle that would capture the
identity *after* the erase, under a session that is being replaced, does not run.

`AccountSwitcherEraseRaceTest` reproduces the race against a real database and the real
eraser: with the pre-fix switch the departing account's document is back after the
erase. `SyncCoordinatorAccountSwitchBarrierTest` pins the barrier's own contract — the
wait, the served follow-up, the release on failure and on cancellation.

## Links

- Issue #3807
- [Switching users delivers, then erases](2026-10-05-switching-users-delivers-then-erases-the-departing-user.md)
- [Profile erase ends the sync history of its incarnation](2026-12-18-profile-erase-ends-sync-history.md)
- [Separate change](../../openspec/changes/account-switch-and-clock-drift/proposal.md)
