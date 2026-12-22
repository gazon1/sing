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

A patch whose every operation is a real deletion is a cleanup and is still let
through: the rows of a deleted profile are cleaned up by their own deletions, and
refusing those would leave content under a namespace nobody can reach.

A real deletion is stricter than "the field is `deletedAt` and there is a value".
The server turns the operation's value into the row's typed `deleted_at`, and
`sync_to_millis` — the same function that fills the column — returns NULL for a
value it cannot read: `NULL`, an empty string, a string that is not a timestamp. An
operation carrying such a value deletes nothing: the row it creates has no tombstone,
and the namespace of a deleted profile comes back as a namespace with a **live row in
it**. So the cleanup rule asks the value the question the server asks it, and the
operation has to be a `set` as well — an operation that says `unset` asks for the
tombstone to be cleared, which is the opposite of a deletion. A patch with no
operations at all is not a cleanup either.

The answer is the same as for any other write into a dead namespace: `ok: false`,
`conflict: true`, `error: 'profile_deleted'`, counted in `failed`, with no
document, no event and no row in the applied-patches ledger.

## The snapshot answers from the server's own column

The tombstone of a profile is `sync_profiles.deleted_at` — the server's own record
that the profile is gone. The document's own `deletedAt` is the client's statement
about it, and the two can disagree, because the document is merged per field: a
client that wrote an empty `deletedAt`, or one that is not a date at all, leaves
the document saying something the column does not say.

The snapshot used to complete the document from the column only when the document
carried no `deletedAt` key at all, so a document that carried one kept it — and the
snapshot handed the client a deleted profile as a live one. The client reads a
document without a tombstone as a live profile and writes it back, and the namespace
of a deleted profile came back that way.

So the column answers, always: when `deleted_at` is set, the snapshot says so, in
the server's own rendering of the instant, whatever the document says. A live profile
is unchanged — the snapshot adds nothing to it. The owner filtering, the ordering,
the boundary and the owner lock are the ones the body already had.

## The account's writes are serialized

`sync_batch_apply` takes the owner advisory lock that `sync_profile_snapshot` takes,
and holds it until its transaction ends. The lock is not new: ADR
`2026-12-18-the-owner-lock-serializes-sync-writes-and-the-profile-snapshot` gave it
to both, and the compatibility migration of the same day re-created
`sync_batch_apply` without it.

The refusal needs it back. The tombstone read is an answer about the account's
state, and an answer taken while another write of that account is still running is
not an answer about the account: a deletion of a profile and a write into its
namespace must be ordered against each other. With the lock, the snapshot's
`boundaryLsn` stays a commit watermark as well. The lock is taken after the
authentication and the format checks, which are about the request, and before the
tombstone read, the idempotency read and the first write, which are about the
account.

## Client state

`profile_deleted` joins `SyncProtocol.TERMINAL_ERRORS`, so `PatchResult.isRetriable`
is false for it and the retry loop cannot spend the budget on a question whose answer
is fixed. `PushPhase` reads the code before the retriable branch and shelves the
patch: the in-flight shadow is released under the **row's** scope, a dead-letter row
is written under the row's owner, and the outbox row is deleted.

No local table is added. The dead-letter shelf already exists, and it is where work
that cannot be delivered belongs.

The shelf keeps the profile the patch belongs to. The dead-letter row carries the
owner, and its payload is the patch itself; a patch that says nothing about its
scope — a patch queued before the scope was a field of the patch — would therefore
be shelved without saying which profile it belongs to. Such a patch takes the scope
of the outbox row it is shelved from, and a patch that names its own scope keeps it.
No schema change is needed for that: the scope is a field of the payload.

## Rollback risk

The server change is forward-only and changes the behaviour of a push into a
tombstoned profile from "applied" to "refused". A client that does not know the
code retries it; a client that knows it shelves the patch. Rolling the migration
back restores the old behaviour, and the tombstone rows are untouched by it.

The highest-risk path is the client's: a patch that is shelved is a patch the user
does not see delivered. That is why the shelf is used rather than a delete, and why
the recovery surface is named as follow-up work (#3550) rather than assumed.
