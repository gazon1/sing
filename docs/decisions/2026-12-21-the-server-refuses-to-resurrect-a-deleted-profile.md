---
title: "The server refuses to resurrect a deleted profile"
date: 2026-12-21
status: accepted
tags: [sync, profiles, server, protocol, database]
issue: "#3543, #3547"
---

# The server refuses to resurrect a deleted profile

## Context

ADR `2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope` made the
profile a **document in the account scope**, so a deletion travels to every device of
the account and not only to the devices working in the deleted namespace. The
tombstone is recorded: `sync_profiles` keeps the profile's row with `deleted_at` set,
and the feed delivers it as the `deletedAt` field every other soft deletion uses.

Recording a tombstone is not the same as honouring it. `sync_batch_apply` accepted any
patch whose target profile carried a tombstone: the row was found, the fields were
merged, and the namespace came back. A device that was offline when the profile was
deleted still held the profile and still pushed its rows; the server took them. The
profile's own document kept its tombstone, so the profile did not come back as a live
row — but the namespace came back as a namespace **with content in it**, and a stale
backup restored the same way.

That is the resurrection the open epic names (#3543): a deleted profile id that a
stale client or an old backup can fill again. The guarantee the epic asks for is the
stronger one — *no resurrection*, server-side — and the epic's follow-up (#3547) is
the client half of it: a refused patch must be visible and recoverable rather than
retried forever.

The same decision was reached earlier under a different transport. ADR
`2026-12-14-profile-lifecycle-is-a-separate-account-feed` designed a separate
lifecycle feed whose server "refuses a push for a tombstoned profile"; that feed was
superseded by the account-scope document, and the refusal was dropped with it. This
ADR puts the refusal back — on the transport that actually shipped.

## Idea

The refusal belongs in the server's apply path, because that is where the truth is:
`sync_batch_apply` is the only writer of `sync_profiles`, and only it can say that
the profile it is about to write into is dead.

The refusal has to be distinguishable from an ordinary failure. A patch that is merely
late should be retried; a patch that targets a dead profile can never be delivered,
because the id is never given back. So the server answers with a permanent error code,
and the client shelves the patch on the dead-letter shelf instead of retrying it until
the budget runs out.

## Decision

**The tombstone is read before anything is applied.** `sync_batch_apply` computes the
profile a patch is about: for a patch of type `profile` that is the patch's entity,
for every other type it is the patch's scope. It then reads the row
`(owner_id, id = that profile, profile_id = '')` in `sync_profiles` — the account-scope
row that holds the tombstone — and refuses the patch when `deleted_at` is set.

**The refusal is per patch, not per batch.** One patch for a dead namespace does not
hold up the patches for the namespaces that are alive, and a batch that carries both
is answered patch by patch, so the client can act on each answer separately.

**The refusal is a permanent, named conflict.** The server answers the patch with
`ok: false`, `conflict: true` and `error: 'profile_deleted'`, and counts it in
`failed`. The code is named rather than a bare false because the client has to treat it
in a way no transient failure may be treated: the patch can never be delivered, so it
leaves the retry loop.

**A patch that only deletes is still let through.** A patch whose every operation
writes `deletedAt` is a cleanup, and the rows of a deleted profile are cleaned up by
their own deletions. Refusing those would leave the server holding content under a
namespace nobody can reach, and would make the profile's own deletion — which is such
a patch — unapplicable to a profile that was already deleted elsewhere.

Only deletes means *only real deletions*: every operation names the field
`deletedAt`, sets a value, and the value is **a date the server can read**. An
operation with no value deletes nothing — the server writes the operation's value
into the row's document, and a document whose `deletedAt` is null says 'not deleted'
while the row's own `deleted_at` still says otherwise. A patch that carried such an
operation was therefore letting a device write 'alive' over a tombstone, and it is
refused like any other write into a dead namespace. A patch with no operations at all
is not a cleanup either: it deletes nothing, and answering it as if the profile were
alive would be a lie.

The value has to be a *date*, and that is the part a first version of this rule got
wrong. The server turns the operation's value into the row's typed `deleted_at`, and
`sync_to_millis` returns NULL for a value it cannot read: an empty string, and a
string that is not a date at all. An operation carrying such a value deletes
nothing — the row it creates has no tombstone, and the namespace of a deleted profile
comes back as a namespace with a **live row in it**. That is the resurrection this
ADR exists to prevent, arriving through the very door the cleanup was supposed to
be. So the value is read with `sync_to_millis` — the same function that fills the
column — and one parser of a timestamp answers for both, rather than two parsers
answering the same question and possibly answering it differently. The operation
has to be a `set` as well: an operation that says `unset` asks for the tombstone to
be cleared, which is the opposite of a deletion.

**The snapshot answers from the server's own column.** The tombstone of a profile is
`sync_profiles.deleted_at` — the server's record that the profile is gone. The
document's own `deletedAt` is the client's statement about it, and the two can
disagree, because the document is merged per field. The snapshot used to complete
the document from the column only when the document carried no `deletedAt` key at
all, so a document that carried one kept it — and a document whose `deletedAt` was
empty, or was not a date at all, hid the tombstone from the snapshot. The client
reads a document without a tombstone as a live profile and writes it back, and the
namespace of a deleted profile came back that way. So the column answers, always:
when `deleted_at` is set, the snapshot says so, in the server's own rendering of the
instant, whatever the document says. That rendering is a **UTC ISO-8601 instant**
(`YYYY-MM-DDTHH:MM:SS.mmmZ`), and it is the contract: the snapshot does not echo the
string the document happened to carry. The client reads `deletedAt` as an instant and
asks only whether it is there, so the shape of the string is a representation and not
a value — and a client must not come to depend on it. A live profile is unchanged —
the snapshot adds nothing to it.

**The account's writes are serialized.** `sync_batch_apply` takes the owner advisory
lock that `sync_profile_snapshot` takes, and holds it until its transaction ends. The
lock is not new — ADR
`2026-12-18-the-owner-lock-serializes-sync-writes-and-the-profile-snapshot` gave it
to both, and the compatibility migration of the same day re-created
`sync_batch_apply` without it. The refusal needs it back: the tombstone read is an
answer about the account's state, and an answer taken while another write of that
account is still running is not an answer about the account. With the lock, a
deletion of a profile and a write into its namespace are ordered against each other,
and the snapshot's `boundaryLsn` stays a commit watermark. The lock is taken after the
authentication and the format checks, which are about the request, and before the
tombstone read, the idempotency read and the first write, which are about the
account.

**The client shelves the patch instead of retrying it.** `profile_deleted` is a
terminal error: it is in `SyncProtocol.TERMINAL_ERRORS`, so `PatchResult.isRetriable`
is false for it. `PushPhase` reads the code before the retriable branch and files the
patch as a **terminal rejection**: a dead-letter row written under the `reject:` key,
the in-flight shadow released under the **row's** scope, the outbox row deleted — so
the work is visible to a human and is never offered to the server again. The row is not
applied and not deleted from the server's point of view: it never lands.

The `reject:` key is what makes «never again» true, and it is the reason the refusal
is filed as a terminal rejection rather than as an exhausted patch. A plain-keyed
shelf row is **returnable**: the next reachable cycle puts it back on the queue, and
the server — which still holds the tombstone — refuses it again, for as long as the
profile stays gone. The refusal would be asked over and over. See ADR
`2026-12-21-a-terminally-rejected-change-is-kept-and-never-resent`.

**The shelved patch keeps the profile it was queued under.** The dead-letter row
carries the owner, and the payload it carries is the patch itself. The profile is kept
in the shelf row's own `profile_id` column — the outbox row is the only thing left
that says which profile a patch was queued under, so the row's profile travels with it
and putting the patch back where it came from is not guesswork. The payload is the
patch as it was queued, byte for byte: the row's profile is the source, not the profile
that happens to be active when the refusal arrives.

**The move is ordered, and it is repeatable: the shelf, then the marker, then the
queue.** The dead-letter row is written first, the in-flight shadow is released
second, and the outbox row is deleted last. Nothing is given up before the patch is
in a durable place — the shelf is that place, so it is written first; the marker says
that nothing is in flight, and that is only true once the patch is on the shelf rather
than in the queue, so it is released second; and the queue is the last copy of the
user's work until the shelf holds it, so it is emptied last. The other order — release
the marker, then write the shelf — leaves the local sync state half changed when the
write fails: the queue still holds the patch, the shelf does not, and the marker says
that nothing is in flight.

The three stores are moved **in one transaction**, so the order above is not what
makes the move safe — the transaction is. A transfer that wrote the shelf row first
and deleted the outbox row second could lose the change between the two statements;
one that deleted first and wrote second could lose it the other way round. Both halves
move together or not at all. The order of the statements is kept anyway, because it is
what a reader of a failure has to reason about: a failure between any two of the three
leaves the patch on both sides, and the next cycle shelves it again — the shelf's
insert replaces the row of the same patch id, so the repeated move lands on the same
row rather than a second one.

**The duplication is acceptable; the loss and the second row are not.** A patch that
is on the queue and on the shelf at the same time is a patch that has not finished
moving, and the next cycle finishes the move. That is the price of not throwing the
user's work away between stores that are not one transaction, and it is a transient
state rather than a state the sync layer settles in. The two outcomes that are not
acceptable are the patch being lost — the queue row gone and the shelf row never
written — and one patch id holding two rows on the shelf; the shelf's key is the
patch id, so the second shelving lands on the first one's row.

**The shelf keeps what the recovery surface will need, and the recovery surface is
not built here.** The dead-letter row carries the patch id, the owner, the reason
the server refused, and the payload — the patch itself, with the profile it belongs
to, so a shelved patch still says where it came from. Putting it back where it came
from is follow-up work (#3550); this change only guarantees that the material for it
is still there.

**The check does not widen the RPC surface.** The refusal is part of the existing
`sync_batch_apply` body, not a new RPC, and `sync_protocol_policy()` is revoked from
`public`, `anon` and `authenticated` and granted to `service_role` only — the policy
table is server-side configuration, not something a client may read.

## Rationale

The alternative was to leave the tombstone as a record and let the client decide. That
makes the guarantee a property of every device rather than of the server: a device
that has not yet learned of the deletion still pushes, the server still takes the
write, and the account holds two truths until every device happens to be current. A
guarantee that depends on the client being up to date is not a guarantee.

The check could have been a *soft* one — apply the patch but keep the tombstone — and
that would have been cheaper. It would also have left the namespace populated under a
profile id that the account has been told is gone, and a second device pulling the
profile's content would receive rows for a profile that does not exist. The refusal is
the answer that keeps the server's state and the account's truth the same thing.

The refusal is placed in `sync_batch_apply` rather than in a trigger or a constraint,
because the answer has to be **per patch**: a constraint could only reject the whole
statement, and one dead namespace would then hold up the whole batch.

## Consequences

- The server migration is forward-only and changes the behaviour of a push into a
  tombstoned profile from "applied" to "refused". A client that does not know the
  code retries it; the code is terminal for a client that knows it, and the patch is
  kept on the dead-letter shelf rather than lost.
- A patch that was queued before the deletion and is delivered after it is refused,
  even if the deletion was made by another device. That is the point: the deletion is
  account-wide and final.
- The profile's own document still travels as a document: renaming a profile that was
  deleted elsewhere is refused as `profile_deleted`, and the tombstone the delete
  wrote stays where it is.
- Cleanup deletions under a dead profile are still accepted, so a server that holds
  rows of a deleted profile can be emptied by the deletions that were queued before
  the deletion arrived. A deletion that carries no value is not one of them: it is
  refused, because accepting it would write 'not deleted' over the tombstone. A
  deletion whose value is not a date is not one of them either — it would leave a
  live row in a dead namespace, which is the resurrection itself.
- The snapshot of the account's profile documents now answers from the server's own
  `deleted_at` column, so a document that carries an empty or an unreadable
  `deletedAt` can no longer present a deleted profile as a live one. The snapshot's
  tombstone is the server's own rendering of the instant, so it is written as
  `YYYY-MM-DDTHH:MM:SS.mmmZ` rather than in whatever shape the document happened to
  carry.
- The client-side half of the guarantee — a recovery surface for the shelved work —
  is still follow-up work (#3550). What this change guarantees is that the work is
  not destroyed and not retried forever.
- The dead-letter shelf keeps the patch under the account and profile that queued it,
  not under the profile that is active now, so a profile switch cannot file it under
  the wrong account. A patch that was queued before the scope was a field of the
  patch gets the scope of its outbox row on the way to the shelf, so the shelf never
  holds a patch that has lost the profile it belongs to.
- The owner lock is restored rather than introduced: the function that took it was
  re-created without it when the protocol-compatibility gate was added. A server that
  runs the migrations in order holds the lock again from the tombstone migration
  onwards, and the regression test applies the whole chain so that the restoration is
  proved against the chain as it stands and not against the chain as it was.

## Links

- Issue #3543, #3547, #3550
- ADR `2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope` — the transport this refusal rides on
- ADR `2026-12-14-profile-lifecycle-is-a-separate-account-feed` — the superseded decision that promised this refusal
- `infra/supabase/migrations/2026-12-21-profile-tombstone-refusal.sql` — the apply path with the tombstone check, and the snapshot's body, which answers from the server's own tombstone
- `infra/supabase/migrations/2026-12-21-sync-protocol-policy-acl.sql` — the policy table's grants
- `docs/sync-server-integration-test.sql` — scenario SQ-27, the refusal against a live database
- `infra/supabase/tests/2026-12-21-profile-tombstone-refusal-regression.sql` — the refusal, the cleanup rule, the lock and the ACL, against a live database
- `infra/supabase/tests/2026-12-18-sync-profile-snapshot-boundary-regression.sql` — the owner lock, proved with connections of its own
- ADR `2026-12-18-the-owner-lock-serializes-sync-writes-and-the-profile-snapshot` — the lock this refusal needs back
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncProtocol.kt` — `profile_deleted` and the terminal-error set
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PushPhase.kt` — the dead-letter branch
- `docs/architecture/sync.md`
