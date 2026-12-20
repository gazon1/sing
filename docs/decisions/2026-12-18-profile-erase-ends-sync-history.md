---
title: "Profile erase ends the sync history of its incarnation"
date: 2026-12-18
status: accepted
tags: [profiles, sync, database]
issue: '#3713'
---

# Profile erase ends the sync history of its incarnation

## Context

A profile deletion commits its content and profile-row removal together.
The pull processes documents, shelf rows, shadows and cursors in separate
transactions. Each transaction can validate the profile's existence, but an
old pull can survive the removal and subsequent restoration of the same id.
The backup importer restores profile ids and creation times from its payload.
The current liveness predicate cannot distinguish those two incarnations.

## Idea

Use the database as the serialization boundary for a profile's lifetime.
Carry the identity of that lifetime with inbound work across suspensions.

## Decision

Capture a database-owned incarnation token for the named profile when a pull
starts. Validate the token and persist each document, shelf row, shadow,
cursor and successful-sync mark within its write transaction. A profile
created in an absent namespace receives a fresh token, including when a
backup restores its old id. Ordinary updates retain the existing token.
Account-scoped and default-profile writes retain their existing semantics.

The profile deletion transaction removes the profile's content, state,
shadow, shelf and queue rows for the exact owner/profile. It retains the
account-scoped deletion announcement and the outbox rules for the delete:
the announcement is queued in the account scope, and the account scope's
rows survive the delete of a profile.
The user's confirmation of unsent changes must cover any outbound shelf
entries removed with that profile and the queued patches that go with it.
Legacy unassigned rows cannot be assigned to a deleted profile by guessing.
Account erasure removes all metadata of that exact owner, including rows of
removed profiles.

The commit of deletion is its linearization point. For each inbound write,
the checked transaction's commit is the other point. A write committed
before deletion is removed by that deletion. A write whose transaction
observes a missing or different incarnation is refused. The cursor and
success mark cannot be stamped for a refused write. Incomplete writes keep
the event retryable for a live incarnation. A subsequent incarnation begins
with a fresh cursor and a new pull.

## Rationale

A mutex keyed by owner/profile costs process-local coordination and cannot
serialize independent database instances. A transaction that checks only
row existence is inexpensive and handles removal without recreation, which
is the protection implemented in the reliable-sync specification. The backup
restore path can recreate the same id and timestamp, so existence cannot
prove that a suspended pull still names the same lifetime.

The incarnation check adds a small durable value and a comparison to the
existing transactions. It needs no network-spanning transaction and no
process-global lock. The implementation must preserve unrelated profiles'
ability to make progress and use SQLite's existing short write transactions.

The queued patches of a deleted profile go with it for the same reason the
cursor goes: the push takes the rows of the active profile only, so a row
that outlives its profile is never sent. The pending snapshot reads the
whole owner's queue, so such a row would keep the account reporting work
that can never be delivered — a stuck state that no amount of syncing
resolves. The deletion is where the user is told that unsent changes are
lost, so it is where they are lost.

## Consequences

The incarnation token, deletion cleanup, restart semantics and deterministic
both-order tests are a separate OpenSpec change. No schema or lifecycle
protocol is changed by this decision document. The implementation must cover
both local and remote profile deletion and backup profile restoration.
The owner-erasure race was reproduced on independent Room instances in
`SyncProfileLivenessGuardTest`: a held account pull recreated both its
diagnostic row and its sync state after a completed erase with the same session.
The maintainer accepted extending PR #3684 to this boundary on 2026-12-19.

The owner has a separate durable incarnation. Capture it with the profile
incarnations and cursor before network I/O. Every inbound write validates
the owner as well as the named profile. Account scope and default profile
require the owner's incarnation only. The owner erase executes in one Room
write transaction, rotating the owner identity with its content and sync
metadata removal. A rollback or cancellation before commit leaves both the
data and the old identity intact. Retries use the committed owner identity.
After removal, a fresh sync scope uses a zero cursor rather than the legacy
flat cursor. This resolves the account erase ordering and failure boundary
of #3743 within PR #3684.

## Links

- Issue #3713
- [Profile liveness on pull writes](2026-12-17-a-pull-write-needs-a-live-profile.md)
- [Profile writer guard](2026-12-14-a-writer-may-not-save-into-a-profile-that-is-gone.md)
- [Sync state on account erase and claim](2026-12-18-sync-cursors-belong-to-the-server-account.md)
- [Separate change](../../openspec/changes/2026-12-18-profile-erase-ends-sync-history/proposal.md)
