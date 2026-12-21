---
title: "The Protobuf transport is a second wire, not a second implementation"
date: 2026-12-18
status: accepted
tags: ["sync", "protobuf", "transport", "architecture"]
issue: 3757
---

# The Protobuf transport is a second wire, not a second implementation

## Context

The sync protocol has a binary contract (`sync.v1`, #3755) and an ingress that
speaks it (#3756). What was missing is the other half: the client side, and
the proof that the second wire reaches the same application behaviour as the
first.

The risk is not that the binary transport is slow or large. The risk is that it
becomes a SECOND IMPLEMENTATION: a second builder of the server's arguments, a
second reading of a refusal, a second merge, a second cursor rule. Each of
those would look correct on its own, and each would drift from the JSON
transport silently - a document that merges differently on one wire than on
the other is a defect that only a user notices, weeks later, in a conflict they
cannot explain.

The properties that must hold:

- The two transports must send the server the SAME arguments. The merge, the
  idempotency cache and the row-level policies read those arguments.
- The two transports must read the server's answers the same way, so a refusal
  means the same thing on both and the queued work stays queued on both.
- The engine must not know which transport it is talking to: one
  `SyncApiClient`, two implementations of it.
- The JSON transport keeps working. Old clients, the deployed app and the
  server all keep speaking it.
- Nothing about the payloads or the credentials may be logged.

## Idea

- The Protobuf client is an implementation of the SAME `SyncApiClient`
  interface, speaking the SAME protocol model.
- The arguments both transports send are built by ONE builder, in
  `core.sync.SyncRpcPayload`.
- The claim is proven twice: once transport-neutrally (the same scenario
  through both clients, compared), and once against a real PostgreSQL.

## Decision

### The client is an adapter, not a client

`ProtobufSyncApiClient` implements `SyncApiClient` and holds a transport that
puts bytes on a path and reads bytes back
(`core.sync.binary.SyncBinaryTransport`). It speaks the protocol's own model -
`BatchPushRequest`, `SyncEventsPage`, the same refusals - so the engine is
handed the same interface and cannot tell the two transports apart.

It does NOT merge, does NOT validate and does NOT decide what a refusal
means. A refusal becomes an error through the SAME `toAppError()` the JSON
client uses, so the two transports cannot disagree about what a refusal is.

### The arguments are built once

`core.sync.SyncRpcPayload` owns the parameters of `sync_batch_apply`,
`sync_events_since` and `sync_profile_snapshot`, and the reading of their
answers. The JSON client sends them to PostgREST as they are; the ingress
decodes the Protobuf request into the protocol's model and sends the SAME
arguments. The server therefore receives byte-identical arguments on both
wires - and that is the property the whole design rests on.

The one difference between the wires is a difference of HISTORY, not of
behaviour: the JSON transport has a legacy call shape because it has OLD
clients, and the Protobuf transport has no old clients, so it always speaks the
capabilities-aware shape.

### The identity never travels as an id

The transport port carries bytes and nothing else. The caller's credentials are
the transport's business - the Ktor implementation adds the session's token -
so a client can never name an identity, and a client that can name an identity
is a client that can name somebody else's.

### The transport is measured, and the measurement says nothing about the data

`SyncTransportMetrics` counts `transport/operation/outcome` behind a mutex. It
records no payload, no document, no header and no token: the ingress sees the
user's documents, and the logs of a sync service are the one place that data
ends up copied somewhere nobody chose. Both transports count under the same
failure code (`sync.rpc_failed`), so the rollout dashboard says "the sync
transport has errors" rather than "the Protobuf transport has errors".

### The proof is transport-neutral, and it is against a database

`SyncTransportContractTest` (in `:sync-ingress`) drives one scenario through
the JSON client and through the Protobuf client - the latter through the real
ingress codec - and compares BOTH the answers and the arguments that reached
the backend. The second half is the one that matters: the answers could agree
by accident on a simple case, but the arguments cannot agree unless they are
literally the same bytes.

`PostgresSyncTransportIntegrationTest` (in `:sync-integration`) makes the same
claim against a real PostgreSQL with this repository's sync schema applied: the
same patch over both wires produces the same document, the same event and the
same cursor; the idempotency cache is ONE cache across the wires; the
caller's `auth.uid()` is the caller on both; and one account's traffic is
invisible to another. The suite needs a DSN and is NOT wired into `check`: it
FAILS without a database rather than skipping, because a silent green is the
one thing a suite about behaviour must not be.

### The client is not switched on

The JSON transport stays the default. The Protobuf client exists, is tested and
is not wired into the application: #3764 owns the usage metrics, the support
window and the explicit retirement gate. JSON retirement is NOT part of this
issue.

## Rationale

**One builder, because the merge reads the arguments.** The merge, the
idempotency cache and the validation are the server's, and they read a JSON
document. Two builders would be two documents, and the difference would only
show up as data that lost a conflict on one wire and not on the other.

**One interface, because the engine must not know.** A transport that the
engine had to know about would be a second engine. The engine takes a
`SyncApiClient`; which one it got is not its business.

**The same `toAppError()`, because a refusal is a fact about the request.** The
alternative - the Protobuf client inventing its own failure vocabulary - would
leave the engine unable to tell "the server refused" from "the server was
unreachable" on one wire, and able to tell on the other.

**A transport that cannot name an identity, because an id is a claim.** The
credentials travel with the call and the port carries bytes; nothing in the
client's API lets it point at another account.

**The database as the judge, because only the database can prove it.** The
contract test proves the two transports agree with each other. Only a real
PostgreSQL proves they agree with the server that will serve them - the merge
that runs, the cache that is shared, the `auth.uid()` that is the caller.

**No switch, because the evidence is not in yet.** #3764 owns the metrics, the
support window and the retirement gate. Switching now would put a second wire
in front of users on the strength of a test suite.

## Consequences

- The application can speak the binary wire, and the binary wire is proven to
  be the same wire. The JSON transport is untouched and still the default.
- `core.sync.SyncRpcPayload` is now the ONE place that knows the shape of the
  server's arguments. A change to it changes both transports at once - which is
  the point, and also the reason a reviewer should look at it twice.
- The Protobuf client is not reachable from the app: it is exercised by tests
  and by nothing else, until #3764 switches it on. It is listed in the
  unwired-surfaces baseline with that reason.
- The PostgreSQL suite is opt-in and needs a database:
  `./gw :sync-integration:integrationTest -Psync.postgres.dsn=...`. It is not
  part of `check`, and it fails rather than skips when the DSN is missing.
- The contract's generated code lives in `:sync-proto`, and the Protobuf types
  are kept OUT of the feature modules: a feature that speaks the contract's
  types directly would be a second place where the contract is read.
- No production rollout, no client switch and no JSON retirement happened
  here.

## Links

- #3757 (this decision)
- #3755 - the contract this transport speaks
- #3756 - the ingress this transport reaches
- #3764 - the metrics, the support window and the JSON retirement
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncRpcPayload.kt`
  - the arguments both transports send
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/binary/` - the
  client and the transport port
- `sync-integration/src/test/kotlin/com/singularity/todo/sync/integration/` -
  the PostgreSQL proof
- `docs/architecture/sync.md` - how sync works
