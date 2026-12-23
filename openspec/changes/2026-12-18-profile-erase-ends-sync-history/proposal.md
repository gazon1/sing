# Profile erase ends the sync history of its incarnation

## Why

A profile can be deleted while an inbound pull waits on the server. Existing
transactional liveness checks refuse writes into an absent profile. A restored
profile can reuse its former id, and the old cursor, shadow and shelf can
survive its deletion. The old pull must have a deterministic outcome in that
case as well.

## What changes

- Bind each inbound operation to the lifetime of the profile it started for.
- Erase profile-scoped sync metadata in the transaction that erases the profile.
- Preserve the account-scoped deletion announcement and unrelated scopes.
- Rotate the owner incarnation in the atomic account erase approved for this PR.
- Prove both commit orders, restoration, cancellation and retry on one real
  database with independent instances.

## Scope

Issue #3713. The separate user-visible shelf and retry change continues to own
how pending changes are shown and returned. Account-wide profile protocol
changes and server migration are outside this change.

## Impact

- Capability: `offline-sync`
- Database, sync pull, profile delete and restore boundaries
- ADR: `2026-12-18-profile-erase-ends-sync-history`
