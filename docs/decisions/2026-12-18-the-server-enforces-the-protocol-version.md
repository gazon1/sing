---
title: "The server enforces the protocol version, and the whole batch with it"
date: 2026-12-18
status: accepted
tags: ["sync", "protocol", "compatibility", "sql"]
issue: 3759
---

# The server enforces the protocol version, and the whole batch with it

## Context

The client sends a `protocolVersion` on every patch. The server read it, copied it
into the `sync_events` row it emitted, and then applied the patch anyway. So the
one field that says whether the two ends of the protocol agree was the one field
nobody read: a client speaking a version this server does not understand had its
operations merged, its clocks compared against the stored ones, and its rows
written.

Two other things looked like the gate and were not.

The **device registry** records a protocol version per installation. It is a
settings screen: it says which of the account's devices look out of date. It is
not an authorisation gate, and it cannot be one — a device that never registered
can still push, and a registry row is a statement about the past, not about the
request in hand.

The **event schema version** was a second constant, `EVENT_SCHEMA_VERSION`, naming
a second number next to `CURRENT_PROTOCOL_VERSION`. It was never used: no event
carried it, no comparison read it, and nothing on either side of the wire agreed
on what it was for. Two constants for one number is a second answer to a question
that has one, and the unused one is the one a reader checks.

## Idea

- One place states the policy: the versions the server accepts, and the version it
  emits. The gate and the event writer read it, so they cannot disagree.
- The gate runs before anything is applied, over the whole batch.
- The refusal is machine-readable and says whether the caller can fix it by being
  a newer client.
- An idempotent replay is answered from the idempotency table, whatever the policy
  says now.

## Decision

**`sync_protocol_policy()` is the policy, and `sync_batch_apply` enforces it.**

| Field | Meaning |
|---|---|
| `minProtocolVersion` | the oldest incoming version the server still understands |
| `maxProtocolVersion` | the newest incoming version the server still understands |
| `currentProtocolVersion` | the version the server writes into the events it emits |

Five rules follow from it.

1. **The gate is over the whole batch.** A batch holding one incompatible patch is
   refused as a whole: the supported patches in it are not applied either. A
   client cannot end up with half of a cycle applied, and the outcome does not
   depend on the order the patches happen to sit in.
2. **The refusal is machine-readable.** The response carries `rejected`,
   `error: "unsupported_protocol_version"`, the version the batch spoke, the
   range the server accepts, and `updateRequired`. A client tells "your protocol
   is too old" from "the server is busy" without parsing prose.
3. **The emitted event carries the server's own version**, not the version the
   patch claimed. An event says which protocol the server spoke when it wrote it.
4. **An applied patch id is answered from the idempotency table and mutates
   nothing**, so its version does not gate the batch. A client retrying a patch
   after the policy moved on gets its original answer instead of an error about a
   change that already happened.
5. **The version a patch speaks has three states.** A patch that says nothing
   about its version is a legacy patch and gets the oldest accepted version. A
   patch that says a whole number is checked against the accepted range. A patch
   that says something the server cannot read -- `"abc"`, `-1`, `1.5`, `null`,
   `true`, `{}` -- is neither of those: it is a request the server cannot
   understand, and it is refused. The refusal names the version only when there
   is a version to name.

On the client, the refusal becomes a failure of the push, not an empty answer. The
queued work stays queued: it is the user's edit, the fix is a new build rather
than another attempt, and deleting or dead-lettering the row would lose it or
bury it. The app-level code is `sync.protocol_unsupported`, which is distinct from
the server's `unsupported_protocol_version` because the two answer different
questions — the server says *what* it refused, the app says *what it does about
it*.

**There is one version, not two.** `EVENT_SCHEMA_VERSION` is gone. The events the
server emits carry the protocol version of the event, and that is the version
`CURRENT_PROTOCOL_VERSION` names — the one a client compares against before it
applies an event. The server's policy states the same number in the same
direction: `currentProtocolVersion` is what it emits.

## Rationale

**Why the gate is in the push path and not the device registry.** The registry is
about installations, and a request is about a request. Making the registry the
gate would mean an unregistered device could push anything, and that a stale row
could widen or narrow what a client may write. The gate belongs where the data
is written: it sees the version on the wire, and it runs before the write.

**Why the whole batch and not the offending patch.** A patch is not applied alone;
it is applied in a cycle with the rest of the user's queued work. If the server
applied the supported patches and refused only the incompatible one, the client's
outbox would hold one patch it can never send and the server would hold the other
half of the cycle — a state neither side can finish. Refusing the batch keeps the
client's queue and the server's data in step: nothing moved, and the client can
retry the whole cycle with a build that speaks the accepted protocol.

**Why the cached answer wins over the version gate.** The idempotency table
answers a question about the past: *has this patch already been applied?* The
version gate answers a question about the present: *may this request be applied
now?* A patch that was applied cannot be applied again, so the present question
has no consequence for it. Answering it with an error would strand a client whose
edit is already on the server — the client would keep a queued patch that the
server has already applied, and the queue would never drain.

**Why a malformed version is not a legacy version.** The gate used to answer
every version it could not read with the oldest accepted one, so `"abc"`, `-1`,
`1.5`, `null`, `true` and `{}` all passed as if they were old clients. That read
two different things as one. A legacy client is a client this server understands
and answers with the oldest rules; a malformed version is a request the server
cannot read, and reading it as the oldest one means a client that cannot state
its version writes anyway -- the very thing the version exists to prevent. The
three states are therefore kept apart, and a value is read as a version only when
it is one: a whole number that fits an integer. A number that does not fit is
refused rather than cast, because a client must not be able to make the server
fail by sending a large number.

**Why the version is not the document type.** Compatibility with an older client
is decided by the capability set, which names the document types a client
understands and grows without a version bump. A version means a breaking change
to the *meaning* of the protocol: a field that changes what it says, an operation
that changes what it does, a rule that changes who may write what. The two
mechanisms answer different questions, and one number cannot answer both.

**Why the client keeps the work queued.** The refusal is not transient: waiting
does not make it succeed, and the queued edit will not apply on its own. But the
failure is also not the client's fault, and the fix is a new build rather than a
retry. Deleting the row would drop the user's edit on the floor; dead-lettering
it would move it out of sight. Keeping it queued means the next cycle of a build
that speaks the accepted protocol sends it, and the user sees a message that says
what to do.

## Consequences

- An incompatible push fails loudly and changes nothing on the server. The
  refusal names the versions, so the failure is actionable rather than a code to
  look up.
- The client's outbox keeps the refused work until a build that can send it
  arrives. The rows are visible in the outbox and in the sync status, not lost.
- The server's accepted range is a policy statement, in one function, that a
  future version change edits in one place. The regression test in
  `infra/supabase/tests/` changes that policy in the middle of a transaction and
  proves what happens to a replayed patch and to a new one.
- `EVENT_SCHEMA_VERSION` is gone from the client. Anything that referred to it
  has to say which of the two meanings it meant, and there is only one left.
- The device registry keeps its meaning: it is compatibility information for the
  settings screen, and it is not consulted before a write.
- A patch whose version the server cannot read is refused with the same
  machine-readable refusal as an unsupported one, so neither transport needs a
  new error code. The refusal names no version in that case, because there is
  none to name.

## Links

- #3759 (this decision), #3745 (the epic), #3746 (data preservation)
- `infra/supabase/migrations/2026-12-18-sync-protocol-compatibility.sql` — the
  policy and the gate
- `infra/supabase/tests/2026-12-18-sync-protocol-compatibility.sql` — the
  supported, unsupported, mixed-batch, duplicate and policy-change cases
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncProtocol.kt` —
  the refusal vocabulary and the failure it becomes
- `docs/architecture/sync.md` — the sync reference
