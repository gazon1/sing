---
title: 'The pull cursor moves only over an event that was shelved'
date: 2026-12-17
status: accepted
tags: ['sync', 'architecture', 'storage']
issue: '#2493'
---

# The pull cursor moves only over an event that was shelved

## Reconciliation with dev (2026-12-18, PR #3684, #3793)

The cursor-advancement decision below is historical. It is superseded by
the agreed contract from #3760 and #3793 for Unsupported and Corrupt events,
including advancement after a successful shelf transaction. The transactional
shelf, row protection, scope guards and delivery counter decisions remain accepted.

A supported-protocol event whose document is absent, malformed or cannot be
decoded is Corrupt. The pull attempts its diagnostic shelf transaction. On
success it reports sync.unsupported_event; on write or trim failure it reports
sync.pull_stalled. In either case the cursor holds before the event, later events
are not applied, and the successful-sync mark stays unchanged.

An unknown type or future protocol is Unsupported and holds the cursor without
a corrupt shelf entry. An unappliable event holds the cursor on a recoverable
failure; ScopeGone retains its liveness protection. Applied events, intentional
skips and server capability filtering follow the existing contract. Redelivery
of Corrupt retains the original payload, identity and first-sighting timestamps,
and increments the delivery counter in the receiving scope. Once the event can
be applied, the pull continues; the diagnostic record remains subject to normal
shelf retention.

The implementation of #3760 arrived in dev via #3772. #3783 addressed
preservation of unknown document fields. See the two specifications under
specs/017-reliable-calendar-sync and specs/017-sync-recovery-and-consistent-snapshots.

## Original decision (historical)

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
swallowing it: the row was written, or the write failed and here is the error.
On a failure the pull stops at that event:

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

The write and the trim are one operation on the shelf's side. Written as
separate statements, the shelf could change in between: an erase of the
account - a switch of user - can take the row between the write and the
trim, and a trim of a row that is no longer there is not an error: it
deletes nothing and reports success. The pull would then report the event
as shelved and move the cursor past it, while the row is gone. The same
hole was open on the redelivery path, where the delivery count was bumped
and a bump that reached no row said nothing about the row.

So the shelf writes the row, counts one more delivery when the row was
already there, checks that the row is really on the shelf and belongs to
this account, and trims around it - one transaction, and it says whether
the event is on record. An event that is not on record is not reported as
shelved, and the pull stalls at it the same way it stalls at a write that
failed.

The limit is the caller's to get right, and the shelf says so rather than
assuming it: a limit below one would make the sub-query empty, and the
delete would then take every inbound row of the account - the protected one
included. So a limit below one is refused outright, and a refused limit
deletes nothing.

A pull that stopped is not a successful one. The cursor still moves to the
position before the event - that is what makes the redelivery happen - but
the account's last successful sync is not stamped: the device stopped
before the event, and a timestamp that says otherwise is a claim the
settings screen repeats.

The shelf is required. `PullPhase` takes the shelf as a parameter with no
default and no null, and the production graph wires it: a pull that cannot
shelve has nowhere to put the change it could not read, so it would drop it
and move the cursor past it - the very defect this decision is about. The
parameter has no default so that a caller who forgets it does not compile,
rather than running a pull that silently keeps no shelf.

## What the committed write means

The write and the trim are one transaction, and a transaction that commits
says what it says at the moment it commits: the event was on the shelf. An
erase that runs after that commit is a separate operation - the account is
gone, and its shelved work goes with it - and the pull does not protect a
row from a deletion that comes after the pull's own transaction. A second
check after the commit would not close the gap either: the erase can happen
between the check and the cursor's move.

So the contract is the transaction's: the event was recorded, and what
happens to the record afterwards is the erase's business. Whether an erase
and a pull of the same account must be coordinated - and if so, by which of
the mechanisms (serialising them per owner, a profile generation checked at
commit, or a transactional freshness check) - is a question of its own, and
it is tracked as #3713 rather than answered here. What is decided here is
that the pull does not wait for an erase that has not happened yet.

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
- The write, the check and the trim are one transaction on the shelf's side,
  so an account erased in the middle of them cannot take the row without the
  pull hearing about it.
- A trim's limit below one is refused, and a refused limit deletes nothing.
- A pull that stalled does not stamp a successful sync; its cursor still
  moves to the position before the event that stopped it.
- The shelf is a required parameter of the pull phase and the production
  graph wires it, so a pull that keeps no shelf does not compile.
- A committed write says the event was on the shelf at that moment. An erase
  that runs afterwards removes it, and the pull does not - and cannot - hold
  the row against an erase it did not know about.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PullPhase.kt` -
  the outcome the shelf write reports and the cursor it decides.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncEnginePullDeadLetterTest.kt` -
  the stall, the redelivery, the recovery, and the row that is gone when the
  shelf is done with it.
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncDeadLetter.kt` -
  the write, the check and the trim as one operation, and the row it
  protects.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncDeadLetterDaoStatementsTest.kt` -
  the trim against the real database: tied timestamps, another account, an
  outbound patch.
- `docs/decisions/2026-12-16-the-retry-ownership-is-per-boundary.md` - who
  retries what, and why the shelf is not a retry.
- #3713 - the erase/pull coordination question this decision leaves open.
- #3714 - the measurement of the shelf's extra `SELECT`.
