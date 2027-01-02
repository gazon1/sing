---
title: "The owner lock serializes an account's sync writes and its profile snapshot"
date: 2026-12-18
status: accepted
tags: [sync, postgres, concurrency, boundary]
issue: "#3772"
---

# The owner lock serializes an account's sync writes and its profile snapshot

> **Consolidated (2026-12-18).** The decision is written out in full in
> [`specs/017-sync-recovery-and-consistent-snapshots/spec.md`](../../specs/017-sync-recovery-and-consistent-snapshots/spec.md)
> — sections «LSN и порядок коммитов» and «Сериализация на стороне PostgreSQL».
> That specification is the source of truth for this part of the protocol; this
> file is the record of the decision and of why it was taken.

## Context

`boundaryLsn` is the position the profile snapshot was taken at. The client uses
it to tell the two overlapping halves of the sync apart: an event at or below the
boundary was committed before the snapshot was read, so the snapshot already
carries it and applying the event would put the older document back on top of the
newer one; an event above the boundary is not in the snapshot and has to be
applied from the feed.

The boundary was `max(lsn)` over the account's events, and that number was not
what it claimed to be.

`sync_events.lsn` comes from `nextval('sync_events_lsn_seq')` — an ordinary
PostgreSQL sequence. A sequence hands out values in call order and says nothing
about commit order: a transaction that took LSN 100 can still be running when a
transaction that took LSN 101 commits. So `max(lsn)` was a statement about what
had been *numbered*, not about what had been *committed*, and the snapshot was
not a consistent cut of the account's state.

The race:

1. Transaction A writes a profile, takes LSN 100, and has not committed.
2. Transaction B writes another document of the same account, takes LSN 101, and
   commits.
3. The client calls `sync_profile_snapshot()`. It sees B's event, so the boundary
   is 101. It cannot see A's row, because A has not committed.
4. A commits.
5. The client skips A's event — 100 <= 101 — and A's profile change is gone.
   Nothing will carry it again: the sender believes it succeeded.

The change was lost without any error anywhere: the pull succeeded, the cursor
advanced, and the data was simply not there.

## Decision

Every write of an account and the snapshot of that account take the same
transaction advisory lock, keyed by the account, before they touch anything.

- `sync_batch_apply()` takes it before reading the patch ledger, writing any
  row, or numbering any event. It is held until the transaction ends. A
  concurrent request from the same owner sees the committed ledger entry for
  each duplicate patch ID and returns that entry with `cached=true`. The
  first transaction that commits chooses the payload. If it rolls back, the
  waiting call can apply its payload. A SQL exception rolls back document
  mutations, field clocks, events and ledger inserts from the failed call.
- `sync_profile_snapshot()` takes it before it reads the boundary and the profile
  rows. It is `volatile` for this reason: it waits, and a `stable` function is
  allowed to be evaluated once per statement, which is not a promise this
  function can keep.

The lock key is `public.sync_owner_lock_key(uuid)`, a `hashtextextended` of the
account's id — the same number on every server and after every restart, so every
writer of an account computes the same key without a table.

Two orders are possible, and both are safe:

- The write took the lock first: the snapshot waits for it to commit, and then
  sees both the event and the row it wrote. The boundary covers the change and
  the snapshot carries it.
- The snapshot took the lock first: the write cannot start, so it cannot be
  numbered, so it cannot be below the boundary the snapshot is about to read. The
  event arrives later, above the boundary, and the feed applies it.

`MAX(lsn)` is still the boundary. It is the right number once the ordering is
real: with the writes of an account serialized, an account's events are numbered
in the order they commit in, so the greatest LSN an account has is the position
of its last committed event.

### The alternatives

- **A commit-ordered LSN.** Replacing the sequence with something that numbers
  events at commit time would fix the ordering at its root, but it changes the
  meaning of every LSN the server has ever handed out and every cursor that
  stores one. The lock buys the same guarantee for the one operation that needs
  it, without moving a number that is already stored.
- **Locking only inside the snapshot.** A lock that only the snapshot takes
  serializes nothing: the writes never take it, so they are free to commit around
  it, and the race is unchanged. The lock is a property of the pair, so both
  sides take it.
- **`FOR UPDATE` on the account's rows.** It would need a row to lock, and there
  is none that every write of an account touches — a write of a task does not
  touch `sync_profiles`.

## Rationale

The boundary is only usable if it is a statement about commits. A number that
orders call order can be read while a writer is still in flight, and the client
that trusts it will skip an event it has never seen. The lock makes the snapshot's
read and the account's writes one serial order, so the boundary cannot be read
out of it.

The lock is taken by the *writers* as well as by the snapshot, because the
guarantee is about the pair. A lock that only one side takes is not a lock on
anything.

## Consequences

- Writes of one account are serialized with each other and with that account's
  snapshot. Two accounts never wait for each other: the key is per account.
- `sync_profile_snapshot()` blocks while an account's write is in flight instead
  of returning a boundary that is a lie. The wait is bounded by the write's
  transaction.
- The server takes one advisory lock per batch of patches, once, before the first
  row is touched. The cost is one lock acquisition per transaction.
- The lock is transaction-scoped: a crashed or rolled-back writer releases it.
- The regression is checked against a real PostgreSQL with independent
  connections in
  `infra/supabase/tests/2026-12-18-sync-profile-snapshot-boundary-regression.sql`,
  which fails without the lock. The test does not infer the wait from a delay: it
  asks the server what it thinks, and finds the waiting session in
  `pg_stat_activity` in the lock manager with an advisory lock of its own that is
  not granted, and the account's lock in `pg_locks` under the key the server
  itself computes.

## Links

- Issue #3772
- Specification: `specs/017-sync-recovery-and-consistent-snapshots/spec.md`
- `docs/decisions/2026-12-18-the-pull-cursor-holds-at-an-event-this-build-cannot-read.md`
- `docs/decisions/2026-12-18-the-catch-up-strategy-for-a-type-the-client-gained-late.md`
- `infra/supabase/migrations/2026-12-18-sync-profile-snapshot3-owner-lock.sql`
- `infra/supabase/tests/2026-12-18-sync-profile-snapshot-boundary-regression.sql`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PullPhase.kt`
