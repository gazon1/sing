---
title: "The catch-up strategy for a document type the client gained late"
date: 2026-12-18
status: accepted
tags: [sync, protocol, profiles]
issue: "#3761"
---

# The catch-up strategy for a document type the client gained late

> **Consolidated (2026-12-18).** The decision is written out in full in
> [`specs/017-sync-recovery-and-consistent-snapshots/spec.md`](../../specs/017-sync-recovery-and-consistent-snapshots/spec.md)
> — sections «Возможности и catch-up» and «Согласование snapshot и ленты». That
> specification is the source of truth for this part of the protocol; this file is
> the record of the decision and of why it was taken.

## Context

The server filters the feed by capability, so a client that did not know a
document type never received that type's events — and its cursor moved past
them. There was no answer to what such a client should do about them: the feed
cannot replay those rows selectively without an acknowledgement protocol, and a
snapshot of the type's current state was not a mechanism the protocol had.

The one type in this position is the profile document, which joined the protocol
after capabilities existed. A client that was on an older build has a cursor past
profile events it was never sent.

Two things had to be true at once, and they pull in opposite directions. The
snapshot is the account's state *now*; a feed event is the document as it was
when its event was committed. The two overlap, and an event that was committed
before the snapshot was read is already carried by it — applying the event
afterwards would put the older document back on top of the newer one, which the
cursor would then make permanent.

## Decision

### Catch-up is declared per document type

`SyncContract.CATCH_UP` says, for every syncable type, how a client that gained
it catches up on the events it never received:

| Type | Catch-up |
|---|---|
| `task`, `note`, `project`, `tag`, `tag_group`, `time_entry` | `AlwaysReceived` — they existed before capabilities, so every build that understands them has received their events from the beginning |
| `profile` | `ServerSnapshot` — the account's profile documents, with tombstones |

The matrix is code rather than prose because a rule that lives only in a document
is a rule the next document type ships without, and the contract's own test says
every syncable type has an entry. It is a table and not a framework: there is one
snapshot shape today, and a second type that needs a snapshot of its own is what
would make a shared mechanism worth building. A type added from now on brings its
own recovery.

### The snapshot states where it was taken

`sync_profile_snapshot()` also returns `boundaryLsn`, the LSN of the account's
newest event when the snapshot was read, and the client skips the
snapshot-covered types' events at or below it. The ordering therefore does not
depend on which of the two is read first: the boundary decides. A server that
states no boundary answers zero, which supersedes nothing — the old behaviour,
and the safe fallback.

The snapshot is applied through the ordinary profile pull handler, so live rows
upsert and tombstones remove the profile with its content, and applying it
repeatedly is idempotent. The boundary is recorded only after the snapshot has
been applied: a snapshot that failed to apply has superseded nothing.

## Rationale

The catch-up strategy differs per type for a reason that is a fact about the type,
not about the client: the six types that existed before capabilities have been
received by every build that understands them, from the beginning, so a client
cannot have a cursor past their events. The profile document joined later, so a
client can — and the snapshot is what covers the gap.

The boundary exists because the overlap between a snapshot and a feed is not a
detail: without it, the recovery is not merely incomplete but *wrong*, since the
older document lands on top of the newer one. With it, the ordering is a fact
about the read rather than a hope about the order of two requests.

## Consequences

- A type added to the protocol must bring its own recovery, or declare that it
  needs none. The contract's test says which one it is.
- The server's snapshot RPC gained a field; a server that does not state it is
  answered correctly by the client (nothing is superseded).
- The pull skips the events the snapshot already carries. They are counted as
  applied, because the change is in the local store — courtesy of the snapshot.
- The boundary is only usable if it is a statement about commits; that is the
  subject of
  `docs/decisions/2026-12-18-the-owner-lock-serializes-sync-writes-and-the-profile-snapshot.md`.

## Links

- Issue #3761
- Specification: `specs/017-sync-recovery-and-consistent-snapshots/spec.md`
- `docs/decisions/2026-12-18-the-pull-cursor-holds-at-an-event-this-build-cannot-read.md`
- `docs/decisions/2026-12-17-capabilities-device-registry-and-legacy-clients.md`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncContract.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PullPhase.kt`
- `infra/supabase/migrations/2026-12-18-sync-profile-snapshot2-boundary.sql`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/ProfileSnapshotBoundaryTest.kt`
