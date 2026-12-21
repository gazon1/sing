# Design

## Context

The profile's deletion travels as a document in the account scope (ADR
`2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope`), so the
server holds the tombstone: the profile's own row in `sync_profiles` with
`deleted_at` set.

The tombstone was only ever **recorded**. Nothing stopped the server from accepting a
write that targets a profile it had already deleted: a device that was offline when
the profile was deleted still held the profile and still pushed its rows, and the
server merged them. The namespace came back as a namespace with content in it, and a
stale backup restored the same way.

The architecture decision is recorded in
`docs/decisions/2026-12-21-the-server-refuses-to-resurrect-a-deleted-profile.md`.

## Wire contract

The refusal rides on the existing `sync_batch_apply` — no new RPC and no new wire
shape. A patch whose target profile carries a tombstone is answered with
`ok: false`, `conflict: true` and `error: 'profile_deleted'`, and is counted in
`failed`.

The target is computed the way the server already addresses rows: the patch's entity
for a `profile` patch, the patch's scope for every other type. The tombstone is read
from `(owner_id, id = that profile, profile_id = '')` in `sync_profiles` — the
account-scope row that holds it.

The refusal is **per patch**: one patch for a dead namespace does not hold up the
patches for the namespaces that are alive.

A patch whose every operation writes `deletedAt` is a cleanup and is still let
through: the rows of a deleted profile are cleaned up by their own deletions, and
refusing those would leave content under a namespace nobody can reach.

## Client state

`profile_deleted` joins `SyncProtocol.TERMINAL_ERRORS`, so `PatchResult.isRetriable`
is false for it and the retry loop cannot spend the budget on a question whose answer
is fixed. `PushPhase` reads the code before the retriable branch and shelves the
patch: the in-flight shadow is released under the **row's** scope, a dead-letter row
is written under the row's owner, and the outbox row is deleted.

No local table is added. The dead-letter shelf already exists, and it is where work
that cannot be delivered belongs.

## Rollback risk

The server change is forward-only and changes the behaviour of a push into a
tombstoned profile from "applied" to "refused". A client that does not know the
code retries it; a client that knows it shelves the patch. Rolling the migration
back restores the old behaviour, and the tombstone rows are untouched by it.

The highest-risk path is the client's: a patch that is shelved is a patch the user
does not see delivered. That is why the shelf is used rather than a delete, and why
the recovery surface is named as follow-up work (#3550) rather than assumed.
