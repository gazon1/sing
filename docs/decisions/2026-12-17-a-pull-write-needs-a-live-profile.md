---
title: 'A pull write needs a live profile'
date: 2026-12-17
status: accepted
tags: ['sync', 'architecture', 'storage']
issue: '#3713'
---

# A pull write needs a live profile

## Context

The profile delete and the pull are two writers to one database, and nothing
ordered them. The user deletes a profile on one screen while a sync cycle is
halfway through a page of events, and the delete takes the profile's rows
with it: its content, its dead-letter shelf and its shadow.

The pull then went on writing:

- the shelf took the unreadable event, under a profile that is not there;
- the shadow took the entity, under a profile that is not there;
- and the cursor was moved, which was the worst of them.

The cursor is the position the next pull resumes from, and a cursor written
after the delete says that the events before it are done - for a history
that has just been erased. Those events are never delivered again, and
nothing says so: the account looks healthy, and the change is gone.

The repository layer already had a guard for this - the stale-writer guard,
which asks whether the scope is alive before a write and refuses a write
that would land in a namespace nobody reads. The sync layer's writes were
outside it, and for a second reason besides: that guard reads the profile
and then writes, in two statements, and the profile delete walks straight
through the window between them.

## Idea

The profile's row is the truth about a profile's life: the delete removes
it, and nothing else does. A write that lands after the delete puts rows
back under a profile nobody holds, and a cursor among them says the events
before it are done.

So the check belongs where the write is: in the write's own transaction.
The check and the write are two writes to one database, and the database
serializes them - either the pull commits first and the delete takes its
rows with it, or the delete commits first and the pull's write is refused.
There is no window between them, because there is only one statement.

## Decision

The pull's writes are guarded by the profile's row, and the guard is inside
the write:

- the shelf refuses the row for a profile that is gone, so the event is not
  reported as shelved, and the cursor stays before it - the same stall a
  failed write produces;
- the shadow refuses the row for a profile that is gone, and the pull stops
  there: a shadow is what the next push diffs against, and a diff from a
  base that is not there is worse than no diff;
- the cursor is not moved for a profile that is gone, and no orphan row is
  created for it - the state row is not written for a scope whose profile
  has no row;
- the successful-sync mark is not stamped for a profile that is gone,
  because the mark says "this account is up to date", and it must not be
  said about an account whose history was just erased.

The pull reports this as its own outcome (`sync.pull_scope_gone`), and it
does not stamp a successful sync: a pull that stopped is not a successful
one, whatever stopped it.

The default profile is exempt. It is the account's own namespace, it cannot
be deleted, and its row may not even exist yet on a fresh install - before
the bootstrapper has created it. A guard that refused it would refuse the
very first pull of every account. The repository's own guard says the same
thing in the other direction: see `ProfileAwareCurrentUser.isScopeAlive`,
which answers `true` for that id without asking the database.

The account scope is exempt too, and for a different reason. The account
scope names no profile at all - its profile id is empty - so there is no
profile row to ask about and no profile that could have been deleted under
it. It is not the default profile: the default profile is a profile of the
account, and the account scope is the account's own scope, holding the rows
that belong to no single profile - the profile documents among them. A guard
that asked about it would find nothing and refuse every row the account scope
writes, and the pull would stop on the first unreadable event the account
itself sent - for good, because the server delivers the same bytes on every
cycle. The exemption is therefore about the empty profile id, not about the
default profile's id: `profileId.isNotEmpty() && profileId !=
DEFAULT_PROFILE_ID` is the whole of it.

The stale-writer guard stays as it is. It is the guard for the repository's
writes, and this is the guard for the sync layer's writes: two layers, two
facts to check, one rule - the profile's row.

The rule asks whether the row is there, not whose it is. The profile's owner
column cannot answer that question: `profiles.user_id` is nullable, and it is
null for an ordinary profile - a profile created before an account signed in,
and a profile created while one was signed in, both carry no owner until a
claim gives them one - so a guard that required the owner to match would
refuse the pull of every account whose profiles were never claimed, and it
would refuse it silently: the pull would simply stop. The profile's id is the
primary key of the table, so one id is one profile row, and the rows the pull
writes are keyed by the scope's own owner, so a scope that names another
account's profile writes into its own namespace and reads nobody else's
rows. See `ProfileLiveness`.

## Rationale

A lock would have closed the window too, and would have cost more than it
buys: a mutex around the pull and the erase is a global lock on a path
that runs in the background, and it still would not say anything about the
rows that a pull wrote a moment before the delete took them.

Reading the profile and then writing is what the repository guard does, and
it is enough there: the repository's writes go through one unit of work,
and the guard's window is inside it. The pull's writes are four different
statements in four different tables, and each of them has to carry its own
check - there is no single transaction to put them in, because a pull spans
pages, and a transaction that spans a network call is not a transaction.

Checking again after the commit would not close the gap either: the delete
can happen between the check and the cursor's move. What is decided here is
the order of the two commits, and the pull's part in it: it does not write
into a profile that is gone.

## Consequences

- A pull whose profile is deleted while it runs stops and says so
  (`sync.pull_scope_gone`); it does not move the cursor and does not stamp
  a successful sync.
- The shelf, the shadow, the cursor and the success mark all refuse a
  profile that is gone, and each of them refuses inside its own
  transaction.
- No orphan sync-state is created for a deleted profile: the state row is
  not written for a scope whose profile has no row. A row that was written
  before the delete stays as bookkeeping - the delete does not take sync
  state with it today - but the pull does not put one back.
- The default profile is always alive, so the first pull of a fresh account
  is not refused.
- The account scope is always alive, for the same reason: it names no
  profile, so its shelf row, its cursor and its success mark are written
  without asking about a profile that was never there.
- The fakes answer the same questions as the database - a fake that
  shelved a row for a deleted profile would let a test pass against a guard
  production does not have.
- Whoever commits first wins: a pull that commits first has its rows taken
  by the delete that follows, and a delete that commits first leaves the
  pull with nothing to write into.

  The first half of that sentence is about the *content*: the delete empties
  the profile and removes its row, and the pull's rows of that profile go with
  the profile's content. The sync engine's own rows - the cursor, the shadow,
  the queue and the shelf - are a different thing: the reset's inventory says
  a reset must not touch them (`docs/architecture/wipe-inventory.md`), and the
  queue has to stay for a second reason, because the tombstones the wipe
  enqueues are how the server learns that the rows are gone. So those rows
  survive the delete, keyed by a profile that is gone, and what makes them
  inert is the guard: no write for a profile that is not there, in either
  order. `ProfileDeleteSyncStateTest` reads that behaviour off the real
  database, through the production delete.

## Links

- `core-database/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncDeadLetter.kt` -
  the shelf's guarded write.
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncShadow.kt` -
  the shadow's guarded write.
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncStateEntity.kt` -
  the cursor and the success mark, guarded.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PullPhase.kt` -
  the pull that stops, and the outcome it reports.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncProfileLivenessGuardTest.kt` -
  the guard against the real database.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncProfileLivenessGuardContractTest.kt` -
  the same guard as the fakes answer it.
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/profile/ProfileDeleteSyncStateTest.kt` -
  the other order of the race: the pull commits first, and the delete comes
  after it.
- `docs/decisions/2026-12-17-the-pull-cursor-moves-only-over-a-shelved-event.md` -
  the shelf write and the cursor it decides.
- #3713 - the erase/pull coordination question this decision leaves open.
