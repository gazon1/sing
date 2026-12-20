---
title: "The profile deletion travels as a document, at the account scope"
date: 2026-12-16
status: accepted
tags: [sync, profiles, protocol, server]
issue: "#3627"
---

# The profile deletion travels as a document, at the account scope

## Context

A profile is a namespace of the account: the tasks, notes, projects and tags
under it. The profile **record** — the row that says the namespace exists and
what it is called — was the one part of an account that did not travel.

ADR `2026-12-14-the-profile-record-does-not-travel-yet` recorded that as a
known limitation and named the way out: when the protocol grows
`DocType.Profile`, the fake's profile table and the harness's
`applyAccountProfiles` go away and the profile arrives in the feed like every
other document.

The limitation had two halves, and only one of them was the fake's:

- the fake's table only ever **added** profiles, so a profile deleted on one
  device was created again on the next pull of the other;
- the production delete never spoke to the server at all. The real
  `sync_profiles` table had no tombstone, and `ProfileRepositoryImpl` only
  touched the local database. The fake was faithful to the server here — the
  server had nothing to carry a deletion either.

So the deletion had to be given a shape in the protocol before it could travel,
and that shape had to be one the real server accepts.

## Idea

Make the profile a **document** like a task or a note, and put the deletion in
the document as the `deletedAt` field every other soft deletion already uses.
Put the document in the **account scope**, because a profile belongs to the
account and not to one of the account's profiles.

## Decision

**The wire format.** `DocType.Profile` joins the document types, and the
profile's document is `ProfileDocument`: the profile's own fields (`name`,
`emoji`, `colorIdx`, `isDefault`, `createdAt`, `updatedAt`), the tombstone
(`deletedAt`), and the four fields the server owns (`id`, `userId`,
`serverVersion`, `hlc`) — the same four every other model has, because the
server owns them the same way for every type.

**The deletion travels as a field, not as a flag.** The tombstone is the
document's own `deletedAt` field, written by the ordinary patch machinery.
This is the shape production already uses for every other soft deletion: the
repository sets `deletedAt` on the model, the patch builder diffs it against
the server's state, and the patch carries `deletedAt` as one field operation.
The `isDelete` patch shape is **not** used, and the reason is in the server's
own code: `sync_batch_apply` refuses a patch whose operations are all refused
(`field_not_writable`), and a delete patch carries no operations at all — the
server never reads `isDelete`. A deletion sent that way is dead-lettered on
the first try.

**The scope is the account.** A profile's document is stored under the
**account scope** — the scope whose profile id is empty. A profile is a
namespace of the account: the account's profile list is one list, and a device
that is working in `work` still has to learn that `home` was deleted. The
server already speaks this scope: `sync_events_since` hands an event whose
`profile_id` is empty to every profile's feed, and the client's own
`SyncEvent.belongsTo` treats an empty profile id as "belongs to whichever scope
is pulling".

**The server.** `sync_profiles` is reshaped into the generic document shape
(`doc`, `field_versions`, `server_version`, `profile_id`, `deleted_at`), so the
apply, read and feed machinery the other six types use carries it without a
second implementation. `sync_table_for` learns the type, and the field
allowlist learns `('profile', 'deletedAt', true)`.

**The client.** A profile that is created, renamed or deleted writes its
document into the outbox under the account scope — and it writes it **in the
same transaction as the row**: the create and the rename write the row and the
document together, and the delete writes the tombstone inside the delete's own
transaction, so the tombstone and the row's removal are one step. A profile
that is saved locally and never announced is a profile the other devices never
hear about, and a document that is announced and never saved is a profile they
learn about and cannot open.

A pull applies the document: a document without a tombstone creates or updates
the local profile row, and a document with one removes it (with its content)
instead of creating it again. The shadow of a profile document lives in the
account scope, so the next local diff is against what the server really holds.

**The default profile does not travel.** It is a per-device sentinel with a
fixed id (`default`), and it is the account's own namespace — two devices would
write one row. The repository refuses to delete it, so it never needs a
tombstone either. `isDefault` stays in the model because the server's field
allowlist names it and the contract is derived from the model; for every
profile that does travel the field is `false`.

**Neither do the host's bootstrap seeds.** `ensureDefaults` writes the default
profile and the profiles the host asks for — the MCP host's agent workspace,
for one. They are the host's own rows, made before there is an account to queue
a document for, and they are per-device rows like the default profile: a seed
that travelled would put the tool server's workspace into the user's account.
The write is recorded as an exemption, with its reason, in
`SyncedWriteEnqueuesTest`.

**The fake loses its table.** `SharedSyncServer.registerProfile` and
`profiles(account)` go away with the fake-only channel they carried, and the
fake stops refusing a merge patch that writes `deletedAt` — the real server
accepts that write, and a fake that refuses it would be the thing standing
between the carrier and the truth.

## Rationale

The alternative shapes were all worse:

- **A separate event type for the deletion.** The feed's vocabulary is the
  document types and their rows; a second kind of event would need its own
  handling on every device and its own storage on the server, for one field
  that every other deletion already uses.
- **A row with a `deleted_at` and no document.** That is the column the server
  already keeps — but it is kept *from* the document: `sync_apply_ops` sets the
  column when the document carries `deletedAt`. A row whose tombstone is a
  column and not a field would be merged by a rule of its own, and the field
  clocks that order every other write would not order it.
- **Keeping the profile in the fake's table and adding a delete to it.** That
  is the fake standing in for the production behaviour, which the issue names
  as the thing not to do: the carrier would prove that a channel nobody ships
  carries a deletion.

The account scope was chosen over the deleted profile's own scope for a
concrete reason: the deletion has to reach a device that is working in a
different profile. A tombstone filed under the deleted profile's id is seen by
the devices that are working in that profile — which is nobody, because the
profile is gone — and by no one else.

## Consequences

- The protocol grows a document type, and the server's profile table becomes
  a document table. The change is a protocol change, and it is made here
  rather than as a side effect of something else.
- The profile's delete is now a **real** delete on the receiving device: a
  profile is a namespace, not a trashed document, and there is no trash for a
  namespace. The arch gate that says every synced entity deletes softly is
  taught the one exception, with the reason, rather than left to pass by
  accident.
- The profile's **content** is not part of this change. A profile wipe deletes
  the rows locally, and those rows' own deletions travel by their own rules —
  the same hole every other bulk delete has, and a separate one.
- The default profile is a local row on every device and travels to no one.
- The fake's profile table and the desktop harness's `applyAccountProfiles`
  are gone, and the carrier that used them proves the same thing through the
  feed.

## Links

- Issue #3627
- ADR `2026-12-14-the-profile-record-does-not-travel-yet` — the limitation
  this decision lifts
- ADR `2026-12-14-the-delete-counts-the-queue-where-the-delete-happens` — the
  local delete's guarantees, kept
- Issue #2568 — the account scope of the feed
- `infra/supabase/migrations/2026-12-16-sync_profile_documents.sql`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/profile/ProfileDocument.kt`
