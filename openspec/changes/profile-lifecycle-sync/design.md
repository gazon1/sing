# Design

## Context

This is a cross-cutting, security-sensitive protocol and persistence change. The
architecture decision is recorded in
`docs/decisions/2026-12-14-profile-lifecycle-is-a-separate-account-feed.md`.

## Wire contract

Lifecycle upsert carries an operation ID and the complete profile metadata. Delete carries
an operation ID and profile ID. Changes-since returns current rows after a cursor, ordered
by the account's lifecycle sequence; deleted rows remain in the feed as tombstones.

The owner always comes from the authenticated session. A document patch naming a
tombstoned profile fails with `profile_deleted`, and the server records no normal document
event for it.

## Server concurrency

A lifecycle mutation takes an account-scoped transaction advisory lock, then the
profile-scoped lock; this makes lifecycle LSN order follow commit order within an
account. Document batch apply takes only the profile-scoped lock. Delete also removes
document rows and prior document events in the same transaction. Pull takes no lock
and reads committed rows only.

## Client state

The journal is keyed by operation ID and stores owner, profile, operation and payload.
The account cursor is keyed only by owner. The local tombstone is keyed by owner and
profile and stores the deletion timestamp, lifecycle position and recovered-work count.
The profile row itself is removed; the tombstone is the durable record that prevents ID
reuse.

## Rollback risk

The client schema change is additive, but the protocol is intentionally breaking on the
server for writes to deleted profiles. A migration failure leaves the previous profile
rows intact because the table rebuild is wrapped in the migration transaction. A client
rollback leaves the new journal and cursor tables unused; it does not change document
sync semantics.

The highest-risk path is applying a tombstone: cleanup, tombstone persistence, outbox
retirement and cursor advance are one local transaction, and the cursor is written last.
Failing any step leaves the cursor behind so the tombstone is delivered again.
