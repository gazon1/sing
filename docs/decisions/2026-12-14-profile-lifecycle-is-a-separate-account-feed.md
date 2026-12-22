---
title: "Profile lifecycle is a separate account feed, and the server tombstone is authoritative"
date: 2026-12-14
status: superseded
superseded-by: 2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope
tags: [architecture, sync, profile, security, database, protocol]
issue: "#3543, #3544, #3545, #3546"
---

> **Superseded (2026-12-16):** the separate lifecycle feed was not built. The profile
> travels as a **document in the account scope** instead — one feed, one cursor, one
> apply path — so the whole design below (the dedicated RPCs, the account cursor, the
> lifecycle sequence, the Room journal) is replaced by ADR
> [2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope.md](2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope.md).
>
> One guarantee of this decision survives the change and is delivered separately: the
> server **refuses to resurrect a deleted profile** — a patch that targets a
> tombstoned profile is answered with `profile_deleted` instead of being applied. That
> is ADR
> [2026-12-21-the-server-refuses-to-resurrect-a-deleted-profile.md](2026-12-21-the-server-refuses-to-resurrect-a-deleted-profile.md).
>
> The rest of the document is kept as the record of what was decided here and why.

# Profile lifecycle is a separate account feed, and the server tombstone is authoritative

## Context

Documents already have a per-profile feed with a per-profile cursor. Profiles do not.
`sync_profiles` has no deletion marker, `sync_table_for()` does not accept a profile as
a document type, and the local delete path removes the profile without leaving anything
for the server to deliver later.

That cannot be repaired by pretending a profile is another `DeltaPatch`. A deleted
profile has no active document scope from which a client could discover its deletion,
and a profile document would put lifecycle writes through a merge path whose owner and
cursor are both profile-scoped. The protected property is different: every device that
signs in to the account must see the deletion, including a device currently working in
another profile.

## Idea

Keep the two protocols separate. Profile lifecycle has its own current-state table,
sequence, RPCs, client outbox and account cursor. Document sync keeps its existing
per-profile protocol and learns one new fact: a push for a tombstoned profile is refused.

`sync_profiles` is the authoritative lifecycle record rather than a second event log.
Each row carries the profile metadata, an optional deletion timestamp, and the sequence
number of its most recent lifecycle change. Repeating a delete returns the existing
tombstone instead of appending another event. A lifecycle pull therefore returns current
state ordered by a monotonically increasing account cursor, not a replayable history.

## Decision

**The server keys profiles by `(owner_id, id)`.** The existing global primary key cannot
represent two accounts that both own the literal `default` profile. The migration
rebuilds the table with the composite key, preserves every existing row, adds
`deleted_at`, and assigns every row a lifecycle sequence.

**Lifecycle order has one source.** A dedicated global sequence supplies
`profile_lifecycle_lsn`. A partial unique index makes it unique inside an account. The
account cursor is independent of `sync_events.lsn` and of every per-profile document
cursor.

**Lifecycle mutations and document batches use separate lock scopes.** A lifecycle
mutation first takes an account-scoped transaction advisory lock, then the
profile-scoped lock; this makes lifecycle LSN order follow commit order within an
account. A document batch takes only the profile-scoped lock. A document batch that
gets the profile lock first writes normally; the later delete removes those rows. A
delete that gets the account lock first commits the tombstone; the later batch sees
it and refuses the patch with `profile_deleted`. The pull path is never locked.

**Delete is one transaction and idempotent.** It writes or reuses the tombstone, removes
that profile's document rows and document events, and leaves the tombstone in place.
Creating or updating an already tombstoned ID is refused. A new ID with the same name is
valid.

**Only narrow RPCs are reachable.** Lifecycle metadata is owned by `auth.uid()`, direct
authenticated table access is revoked, `search_path` is pinned, and the RPC surface is
`upsert`, `delete`, and `changes since`. The owner is never accepted from request JSON.
The client verifies that the signed-in account still matches the operation's owner
before and after every lifecycle RPC, so a late response cannot be applied to another
account.

**The client journal is account-scoped.** A small Room outbox stores an operation ID,
owner, profile, operation and payload. The local profile mutation and that intent commit
in one transaction. A retry reuses the operation ID; an account switch leaves another
account's work queued and never sends it under the new session.

**The server's answer to a mutation is applied, not dropped.** The server keeps the row
whose `updatedAt` is the newer one and says which row won in the answer: `stale` means the
update it was sent lost, and the answer carries the row that won. A client that discards
that answer keeps showing a rename the server never accepted, and no pull corrects it — the
row's lifecycle position did not move, so the feed stays silent about the disagreement.

**The local profile table holds the signed-in account's profiles.** The local table keys a
profile by its id alone, and every account's default profile is literally called `default`,
so a row another account left behind is a leftover of the account this device has since
replaced. The feed is account-scoped and authoritative, so such a row becomes the signed-in
account's row. A row that cannot be applied must not be able to end the account's whole
sync: one profile cannot decide whether the account syncs at all.

**A delivery that failed is retried; it does not stop the account.** A lifecycle operation
that could not be delivered stays queued with a backoff, and the operations queued behind it
are still delivered in the same batch. The account's documents do not wait for it: a
profile rename that has not reached the server yet is not a reason to stop syncing tasks.
The pull is the other way around — while the feed cannot be read, the document cycle does
not run, because a stale profile's patches must not be pushed before its tombstone is known.

**Remote deletion is applied before document sync in a cycle.** A dedicated account
cursor advances only after the local cleanup transaction commits. Applying a tombstone
quarantines pending document patches for that profile on the existing dead-letter shelf
with `profile_deleted`, removes only that profile's local content and metadata, and
selects a deterministic fallback. If no profile remains, the local default gets a fresh
ID; the deleted ID is never reused.

**A stale document push is preserved, not reported delivered.** `profile_deleted` is a
permanent refusal, so the patch leaves the retry loop and is retained on the dead-letter
shelf under the account and profile that queued it. This quarantine is an intermediate
policy; an explicit restore UI is outside this change and remains #3550.

**Tombstones are retained indefinitely.** No TTL or compaction is introduced before a
device acknowledgement and offline-retention policy exists.

## Rationale

The separate feed is the smallest protocol that can answer the actual question: did this
account delete a profile while this device was looking somewhere else? Reusing the
document feed would require either making the scope nullable or inventing a synthetic
profile, and both weaken the identity checks the existing sync path relies on.

The advisory lock is shared state without a new queue or event framework. It makes the
race between a delete and a push a database decision, not a client ordering assumption.

Keeping the tombstone in `sync_profiles` avoids a second log that would have to be kept
consistent with the profile row. The operation ID on the client supplies retry identity;
the server's delete operation is naturally idempotent.

## Consequences

- The server migration is forward-only and breaking for old clients: an old client that
  does not know about lifecycle can still read documents, but a push to a tombstoned
  profile is refused instead of silently recreating it. Clients must treat that refusal
  as a permanent conflict and preserve the work for recovery.
- `sync_profiles` gains a composite key and lifecycle columns. Existing rows are
  backfilled with no tombstone and a fresh lifecycle position, so a first lifecycle pull
  at cursor zero discovers them.
- A profile that predates the protocol and has not been touched since the upgrade stays
  unknown to the server until the device touches it. The delete path creates the tombstone row
  itself, so a removal still propagates; no re-seed is needed.
- Profile create, rename and delete now need local durability even while offline. A
  failed journal write rolls back the local profile mutation.
- A remote deletion can change the active profile. The fallback is default if one exists,
  otherwise the oldest remaining profile, otherwise a newly generated default-like
  profile.
- A remote deletion does not silently discard queued document work; the work is
  quarantined on the dead-letter shelf under the original account/profile identity.
  A user-visible recovery surface and backup/restore filtering remain follow-up work in
  #3550.
- The local profile table cannot hold two accounts' profiles at once. A row is taken over
  by the account that is signed in when its feed delivers it, which loses the departing
  account's local copy of that profile's metadata — the copy the server holds, and the
  account's own feed, still carry it.
- A profile name may not be blank. The server refuses a blank name for good, so the rule is
  checked where the mutation is made: a rename that carried one would queue an operation
  that could never be delivered.
- Tombstones grow without bound until a later, separately designed acknowledgement
  policy replaces this one.

## Links

- GitHub #3543, #3544, #3545, #3546, #3550
- the profile lifecycle migration under `infra/supabase/migrations/` (2026-12-14)
- `infra/supabase/tests/profile-lifecycle-server-integration-test.sql` — the lifecycle suite, against a live database
- `docs/sync-server-integration-test.sql` — the document suite the lifecycle migration shares a schema with
- `openspec/changes/profile-lifecycle-sync`
- `docs/architecture/sync.md`
