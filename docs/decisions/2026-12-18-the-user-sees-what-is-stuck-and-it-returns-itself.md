---
status: accepted
title: "The user sees what is stuck, and it returns by itself"
date: 2026-12-18
tags: ["sync", "ux"]
---

# The user sees what is stuck, and it returns by itself

## Context

A user's change to a synchronised document waits in the send queue. While the
retry budget lasts, the queue holds it and the cycle retries it. When the budget
is exhausted, the change is set aside on the dead-letter shelf: the row keeps the
owner, the profile, the payload, the attempt count and the reason, so the work is
not lost.

The user is told nothing about any of this.

- No screen reads the shelf. The queue of pending work and the shelf of abandoned
  work are both invisible; only the shelf's owner is counted, for the account
  screens.
- A cycle in which a change exhausted its budget still **succeeds**. The phase
  reports one failed patch inside an otherwise successful summary, the status
  returns to idle, and the reason goes to the log. The application looks healthy
  while a change sits on the shelf and never goes anywhere.
- The status row on the sync screen distinguishes four states - idle, syncing, no
  connection, error - and none of them says "your change is not on the server".
  "No connection" and "the server did not accept your change" look the same:
  quiet.

The user therefore cannot answer the only question that matters: is this going to
arrive, or do I have to do something? Waiting and giving up look identical, and
the only safe answer - create the task again by hand - is the one that produces a
duplicate on the other device.

## Decision

**The user sees what is stuck, where the work is, and the stuck work comes back by
itself.**

- **The marker sits on the item.** A document whose latest change is not on the
  server carries a visible marker that the change is waiting to be sent. The
  marker is read where the user reads the work - in the list the document lives
  in - not on a separate screen the user has to find.
- **The two silences are different.** "There is no connection" and "the server
  did not accept the change" are reported as different states. Neither of them is
  a silent success, and the user is never shown a healthy sync while a change of
  theirs is unsent.
- **The return is automatic.** A shelved outgoing change goes back to the send
  queue by itself, when a cycle runs and the device can reach the server. There
  is no button, and no rule that asks the user to manage the queue. An unreadable
  incoming event is never returned: the server would send the same bytes again,
  and the shelf is where such an event belongs.

## Rationale

A button makes the user a queue manager. The shelf already knows the change, its
owner and its budget, and the retry machinery already knows how to try again;
asking the user to press anything makes them diagnose their own transport. The
automatic return also costs nothing when it fails: the row stays on the shelf
until the server accepts it, so a failed attempt is a failed attempt and not a
loss.

The marker on the item, rather than a counter on a settings screen, follows the
work. A counter says "something is wrong somewhere"; a marker on the task says
"this one is not on the other device yet", which is the fact the user needs in
the moment they are looking at the task.

Distinguishing the two silences is what makes the marker actionable. "No
connection" means wait; "the server did not accept it" means the change is on the
shelf and the app is trying again by itself. Same marker, different reason, and
the reason is the difference between patience and escalation.

## Consequences

- The engine must tell the two failures apart on the way to the status, and the
  status must carry a state that means "a change of yours is not on the server".
- The marker needs a source of truth that survives a restart: whether a document
  has an unsent change. The queue and the shelf together are that truth, and the
  shelf's rows name the document they belong to.
- The automatic return is a behaviour of the cycle, not of a button, so it is
  exercised by a cycle that runs - and it must not duplicate a change that is
  already queued.
- The behaviour is stated as observable behaviour and is verified on the
  production path: a task that is not on the server shows the marker; a device
  without a connection says so; a shelved change is sent again without anyone
  pressing anything.
- Incoming unreadable events stay on the shelf. They cannot be replayed, and the
  shelf is the only place where an event that this device cannot read can live.

## Links

- Specification: `specs/017-reliable-calendar-sync/spec.md` (the reliable sync
  architecture, in Russian)
- OpenSpec change: `openspec/changes/2026-12-18-the-user-sees-what-is-stuck/`
- Pull request: #3684
