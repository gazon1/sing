---
title: 'The pull cursor moves only over an event that was shelved'
date: 2026-12-17
status: accepted
tags: ['sync', 'architecture', 'storage']
issue: '#2493'
---

# The pull cursor moves only over an event that was shelved

## Context

The pull reads a page of events, applies what it can, and moves the cursor
past what it cannot apply. Two of the cases end in "the event was not
applied":

- the payload is absent, or was written by a newer client - it is not
  corrupt, there is nothing broken to record, and the cursor advances;
- the payload arrived and could not be read - it is not a document, or it
  does not decode into one. This one is corrupt, and the pull writes it to
  the dead-letter shelf: the bytes that could not be decoded are the evidence,
  and a dropped remote change is a divergence between the server's state and
  this device's.

The two cases were treated the same way by the cursor: both advanced. The
shelf write sat in between, and its result was swallowed - a write that
failed was logged and forgotten, and the cursor moved past the event anyway.
So a device whose database could not hold the row dropped the remote change
and said nothing about it: no row, no stall, no redelivery. The event was
gone, and the account looked healthy.

## Idea

The shelf write is part of the handling of the event, not a side effect of
it. An event that was neither applied nor recorded has not been handled, and
the cursor is the only thing that says it was.

## Decision

`PullPhase.recordCorruptEvent()` says what became of the event instead of
swallowing it: the row was written, this caller keeps no shelf, or the write
failed and here is the error. On a failure the pull stops at that event:

- the cursor does not move past it, so the next pull asks from before it and
  the server delivers the same event again;
- the cycle reports the stall (`sync.pull_stalled`), the same report an
  unappliable event makes, so the account does not look healthy;
- nothing claims the payload was saved.

Once the database can hold the row, the next pull shelves the event and the
cursor moves past it. The cancellation is not a failure to report: it is
re-thrown, so a cancelled pull stops where the caller asked it to stop.

The write itself does not change: the same key, the same payload, the same
first sighting's timestamps, one more delivery on a redelivery.

The trim that follows the write is part of the write. The shelf is capped per
account, and the pull trims it after every row it writes, so the trim is what
keeps the shelf from growing without bound - and, before this, it could drop
the row the pull had just written: `failed_at` has millisecond resolution, so
rows tie, and SQLite does not promise an order among rows that tie. A row
written at the cap could fall outside the limit and be deleted by the trim
that followed its insert, while the pull - which saw the insert succeed -
reported the event as shelved and moved the cursor past it. The event was
lost, and nothing said so.

So the trim is told which row to protect: the one the pull has just written.
It is never a candidate for deletion, it is counted among the rows that stay,
and the rest are the newest of what is left, with the key as the tie-break so
the choice is deterministic. A trim that failed is a failure of the write:
the event is not reported as shelved, and the cursor stays before it.

## Rationale

The alternatives were worse. Letting the exception out of the page handling
would also stop the cursor, but the pull would report it as an ordinary
failure with no name for the position the device is stuck at - the reader
would not know whether the event is coming back. Keeping the old behaviour
is the defect itself: the change is lost, and the loss is invisible.

Stopping the pull is also the honest reading of the case. The event is not
permanently unusable - the bytes will never decode, but the *shelf* can
become usable again, and the difference is what the cursor is for. The
unappliable case (a type this client does not know) blocks the cursor for a
different reason, and blocks it forever; this one unblocks itself as soon as
the database recovers.

## Consequences

- A device whose database cannot hold one inbound row stops its pull at that
  event until the database can. The account does not sync the events after
  it until then - which is the point: the alternative was to lose them.
- The shelf write is now on the critical path of the pull, so a failing write
  is a visible stall rather than a log line.
- The classification of the corrupt cases is unchanged: an absent payload
  and a newer-protocol event are still not corrupt, and still let the cursor
  advance.
- The shelf's trim names the row it must not drop. Every implementation of the
  statement - the SQL and the two fakes - keeps the protected row, so a fake
  cannot disagree with the database about which rows survive.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PullPhase.kt` -
  the outcome the shelf write reports and the cursor it decides.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncEnginePullDeadLetterTest.kt` -
  the stall, the redelivery and the recovery.
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncDeadLetter.kt` -
  the trim, and the row it protects.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncDeadLetterDaoStatementsTest.kt` -
  the trim against the real database: tied timestamps, another account, an
  outbound patch.
- `docs/decisions/2026-12-16-the-retry-ownership-is-per-boundary.md` - who
  retries what, and why the shelf is not a retry.
