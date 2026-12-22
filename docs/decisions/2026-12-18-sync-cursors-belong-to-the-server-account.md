---
title: "Sync cursors belong to the server account"
date: 2026-12-18
status: accepted
tags: [sync, profiles, auth]
---

# Sync cursors belong to the server account

## Context

`sync_state` holds the cursor, device identity and scheduling settings keyed
by the owner and profile. Account erasure removes the owner's documents,
outbox, shelf and shadow, but previously left this state behind. A local
account claim also left state under the previous owner.

## Idea

An event-log position has meaning only within the server log whose events
created it. Moving documents and queued patches to a new account transfers
work, but transferring their cursor would claim that events in the new
account's history had already been read.

## Decision

- Erasure deletes all `sync_state` rows of the erased owner, including account
  scope, default profile and previously deleted profiles.
- A claim that changes the owner removes the former local owner's rows.
  Existing state (cursor and settings) of the authenticated account is kept.
  A scope without state starts through the existing first-use path.
- The deletion uses exact owner equality. Other owners' state is preserved.
- The outbound-only shelf release requires the owning account as well as the
  patch id. A caller cannot take a patch filed under another owner.

The maintainer confirmed this choice on 2026-12-18 as part of T037.

## Rationale

Copying the local owner's state could skip events from an unrelated server
history. Clearing the authenticated account's existing state would instead
lose its valid progress and preferences. Removing only the old owner's state
preserves the per-owner cursor contract.

## Consequences

The owner erase and claim operations include the state deletion alongside their
existing sync metadata operations. The claim runs the whole transfer — the data
rows, the outbox, the shelf, the shadow, this deletion and the ownership — in one
transaction, so a failure before the commit leaves the cursor where it was along
with every other row of the transfer. The separate erase/pull ordering and profile
metadata cleanup decision is tracked in #3713.

## Links

- [Reliable calendar sync specification](../../specs/017-reliable-calendar-sync/spec.md)
- [Tasks T033–T037](../../specs/017-reliable-calendar-sync/tasks.md)
- [Offline sync](../../openspec/specs/offline-sync/spec.md)
