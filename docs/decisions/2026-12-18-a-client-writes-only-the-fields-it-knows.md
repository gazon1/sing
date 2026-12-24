---
title: "A client writes only the fields it knows"
date: 2026-12-18
status: accepted
tags: [sync, protocol, fields, compatibility]
issue: "#3758"
---

# A client writes only the fields it knows

## Context

A patch is a diff, and the diff is taken against the **server's** row — the
shadow's confirmed state, which is what the server last told this device the row
holds. The diff is symmetric on purpose: a field that is in the base and not in the
local document is read as *removed*, and the patch says so with an `unset`. Silence
would be indistinguishable from "this client never knew the field", and the server
would keep a value the user has removed.

The server's row can carry a field this client has never heard of. A newer client
wrote it; this build's model has no place to put it, so the local document simply
does not have it — and the symmetric diff calls that a removal.

The server takes that `unset`. Its `sync_field_allowlist` is the *newest* client's
contract, so the field is writable there, and the operation lands: the value is
deleted. The user loses a field of their own document because another device ran a
newer build — and the client that deleted it never intended to touch it. Nothing
reports the loss: the patch was accepted, the row was written, the cursor moved on.

The two cases are indistinguishable on the wire. Both arrive as an `unset` for a
field the server knows and the client does not.

## Decision

A client writes the fields it knows and is permitted to write, and nothing else.

The patch builder restricts the operations of a patch to the writable fields of the
document's type — `SyncContract.SERVER_FIELDS`, the model's own wire names minus the
four the server owns (`id`, `userId`, `hlc`, `serverVersion`). The same list is what
the server's allowlist holds, so a patch cannot name a field the server would refuse
it for.

- A field the contract does not name is **not** unset. It is not the client's to
  delete: the client cannot represent it, so it cannot have removed it.
- A known field the user cleared **is** unset — a `null` value says that outright,
  and that is an explicit removal.
- A known field that disappeared from the local document **is** unset: the client
  can name it, so its absence is a statement.

The rule lives on the client because the client is the side that knows what it
knows. The server cannot apply it: an `unset` it receives is indistinguishable
from an `unset` the client meant, and the server's allowlist is deliberately
version-independent — one list for all clients of a type, so that a client which
knows a field can write it.

## Rationale

The shadow is the client's memory of a row it does not fully own. A field missing
from the local model is not evidence that the user removed it; it is evidence that
this build cannot see it. Reading absence as deletion turns a client's blindness
into a write.

Restricting the operations also keeps a patch acceptable as a whole: the server
applies the allowlist to the patch before it writes a single field, so one field
the server does not accept means the whole patch is refused with
`field_not_writable` and nothing lands.

### The alternatives

- **A per-client allowlist on the server.** The server could refuse an `unset` for
  a field the calling client does not know. It cannot: the server does not know
  what the calling client's model contains, and the field list it holds is the
  newest contract precisely so that a client which *does* know a field can write
  it. Two lists — one per client version — would make the server's notion of a
  row depend on who is asking.
- **Sending the whole document instead of a diff.** Then the client would rewrite
  the unknown field with nothing, which is the same loss by another route.
- **Keeping the unknown fields in the local model.** The model would carry a field
  it cannot interpret, and every reader of it would have to know what to do with
  it. The shadow's confirmed state already keeps the server's row verbatim; that
  is where the unknown field belongs.

## Consequences

- A device running an older build no longer deletes fields written by a newer one.
  Its edits merge with them on the server, and the newer device sees both.
- A patch names only fields the server accepts for its type, so a patch is refused
  whole only for a reason the client could not have known.
- The contract is the list: a document type that is added without its fields in
  `SyncContract` would send nothing. `SyncContractIsTheSourceOfTruthTest` says
  every syncable type is named.
- The regression is checked on both sides: the client's rule in
  `SyncPatchBuilderUnknownFieldTest`, and the server's behaviour — an `unset` for a
  field the allowlist knows does delete the value — in
  `infra/supabase/tests/2026-12-18-sync-unknown-field-preserved.sql`.

## Links

- Issue #3758
- `docs/architecture/sync.md`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncPatchBuilder.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncContract.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncPatchBuilderUnknownFieldTest.kt`
- `infra/supabase/tests/2026-12-18-sync-unknown-field-preserved.sql`
- ADR `2026-10-04-patch-as-field-diff-with-logical-clock`
