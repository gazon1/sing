---
title: "Sync document revisions travel with the event"
date: 2026-12-29
status: accepted
tags: ["sync", "postgres", "migration"]
issue: "#4133"
---

## Context

PostgREST acknowledged a create and two updates with revisions `[1, 1, 2]`.
The feed held three document snapshots without revisions. The released Sync
Engine could apply a newer event while Room kept an older confirmed shadow
whose push revision was already positive.

## Idea

Use the existing PostgreSQL row counter for both answers. A migration snapshot
at a new feed position can establish a comparable state for clients resuming
at any existing cursor. Historical event positions identify deliveries and do
not identify when the corresponding document counter changed.

## Decision

A new row starts at revision 1. A winning update increments the row revision.
`sync_batch_apply` acknowledges the resulting revision and the event stores
it in the snapshot's `data.serverVersion` in the same transaction. The JSON
feed and Protobuf `Value` carry the exact integer from the stored snapshot.
The RPC names, protocol version, field clocks and patch identity rules stay
the same. A fully lost write keeps its conflict result with sentinel 0 and
creates no event. A cache hit repeats the original answer with `cached` set.

The migration drains writers at the patch ledger, moves existing zero row
counters to 1, and appends a snapshot at the actual revision of each row in a
live namespace. Profile tombstones have their own account-scoped snapshot.
The migration leaves original event and ledger rows intact. Reapplying the
local migration chain skips a revision that already has a snapshot.

## Rationale

A replayed snapshot carries the revision captured when it was emitted. A
current-row read at replay time could give a historical state a newer revision.
The migration snapshots also reach clients that have consumed the entire old
feed. The existing Room comparison allows a snapshot at revision 1 to replace
the former ambiguous create and first-update acknowledgement at revision 1.

## Consequences

- Apply the server migration before a consumer cutover. Existing JSON and
  Protobuf clients can read the additive document metadata. The one-time data
  change holds the patch ledger lock and appends feed records for existing rows.
- The engine adapter uses zero for historical snapshots without metadata. An
  explicitly invalid revision fails the pull page. The adapter extracts the
  revision before passing document fields to the engine.
- An acceptance at or below an already confirmed positive revision clears its
  own pending marker and preserves the confirmed fields. The same rule applies
  when an older cached answer carries no revision. Pull confirmation and cursor
  commit keep their existing durable boundaries.

## Links

- [Document revision compatibility](https://github.com/gazon1/sing/issues/4133)
- [Room confirmation audit](../research/2026-12-28-sync-confirmation-room-audit.md)
- [Owner lock and snapshot boundary](2026-12-18-the-owner-lock-serializes-sync-writes-and-the-profile-snapshot.md)
