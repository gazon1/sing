---
title: "The binary sync ingress is a small Kotlin service that forwards the caller's own credentials"
date: 2026-12-18
status: accepted
tags: ["sync", "protobuf", "ingress", "architecture", "security"]
issue: 3756
---

# The binary sync ingress is a small Kotlin service that forwards the caller's own credentials

## Context

The sync protocol now has a binary contract (`sync.v1`), and PostgREST - the
only thing that reaches the sync schema today - speaks JSON. A Protobuf
request cannot be handed to `sync_batch_apply()` as it is, so something has to
stand between the client and the database and decode it.

That something is the ingress, and it is the most security-sensitive component
in the transport: it is the one place where a request that has not yet been
trusted becomes a request that the database will run. Everything the sync
schema does about authorisation - `auth.uid()`, the row-level policies, the
grants, the `SECURITY DEFINER` functions with their pinned `search_path` -
happens inside the database, and the ingress decides which of those still
happen.

The properties that must survive the choice:

- The caller's identity must reach the database as the CALLER's identity. The
  database's `auth.uid()` is the only thing that decides whose rows a
  request may read and whose documents a write lands in.
- No service-role credential. A component that holds one can read and write
  every account's data without asking, and no request it forwards carries
  proof of who was asking.
- The merge, the idempotency cache and the validation stay in the database.
  A second implementation of them is a second sync engine.
- The storage stays JSONB. `BYTEA` would change what the database stores for
  a transport's benefit.
- The JSON transport keeps working throughout.

The options were an edge function inside the existing Supabase project, a
separately hosted Kotlin service, or something already present in the
repository. Nothing was already present: `infra/supabase/functions/` exists
and holds Deno functions for other features, and none of them is a sync
function.

## Idea

- The ingress is a Kotlin service, because the codec and the request mapping
  already exist in Kotlin and the schema is protected by a Kotlin-side gate.
- It forwards the caller's `Authorization` header VERBATIM to PostgREST, and
  holds no credential of its own beyond the project's anon key.
- It builds the database's arguments with the SAME builder the JSON transport
  uses, so the two transports send the same bytes.
- It does not implement any part of the merge. It decodes, hands over, and
  encodes the answer.

## Decision

### The ingress is a Kotlin service: `:sync-ingress`

A JVM module with four files of substance: the port the database is reached
through (`AuthenticatedSyncRpc`), the codec (`SyncIngressCodec`), the routes
(`SyncIngressRoutes`) and the PostgREST implementation
(`PostgrestAuthenticatedSyncRpc`).

It depends on `:shared` for one reason: the arguments it sends have to be
built by the same code that builds the JSON transport's arguments. That code
is `core.sync.SyncRpcPayload`, and the mapping between the contract and the
protocol's model is `core.sync.binary`. A second builder in the ingress would
be a second answer to "what does the server read", and the two would drift -
which is the exact defect the second transport exists to avoid.

### The edge function was rejected

A Supabase Edge Function was the leading alternative, and it was rejected for
three reasons, in order of weight:

1. **Two languages, two mappings.** The function would decode the contract in
   TypeScript or JavaScript, and the request mapping would exist in a second
   language, in a second file, next to a first one in Kotlin. The property
   that matters - "both transports send the same arguments" - would then rest
   on two implementations agreeing rather than on one implementation being
   shared. That is a property a test can no longer check.
2. **The credential question is harder there.** An edge function inside a
   Supabase project has the service-role key in its environment by default.
   The function would have to be written to use the caller's JWT - and
   Supabase's own client libraries, given a service-role key, make it easy to
   forget. A service that CANNOT hold a service-role key is safer than a
   service that can.
3. **Request size and timeout.** A sync batch is the largest thing the sync
   protocol sends, and the edge runtime's request body limit and wall-clock
   budget are both smaller than what a batch and a page of events need. The
   limit is a property of the platform, not something this repository can
   argue with.

### The other alternatives were rejected

- **PostgREST with a BYTEA column, or base64 in JSON.** Changes what the
  database stores for a transport's benefit, and the base64 variant is not
  binary at all - it is JSON with 33% more bytes.
- **A second merge in the ingress.** The merge is the server's; an ingress
  that merges is a second sync engine.
- **A Connect service.** The same shape as the Kotlin service and no
  advantage here: the codec is the hard part and it is Kotlin.

### The identity is forwarded, never interpreted

The ingress reads no claim from the token. It does not parse the JWT, does not
learn who the caller is, and has no parameter anywhere that names an owner.
The caller's `Authorization` header goes to PostgREST as the same string, and
PostgREST turns it into the database's session role - and the database's
`auth.uid()` is the caller, exactly as it is on the JSON transport.

The project's anon key is sent alongside it. The anon key says "this request
came through the project's gateway"; PostgREST reads the ROLE from the
`Authorization` header, so the anon key widens nothing.

### The arguments are the JSON transport's arguments

Every call the ingress makes is built by `core.sync.SyncRpcPayload`:

| Route | Function | Arguments |
| --- | --- | --- |
| POST sync/v1/push | sync_batch_apply | {"p_patches": [...]} |
| POST sync/v1/pull | sync_events_since | {"p_since_lsn": ..., "p_limit": ..., "p_capabilities": [...]} |
| POST sync/v1/snapshot | sync_profile_snapshot | {} |
| POST sync/v1/health | sync_health | {} |

The Protobuf request is first decoded into the protocol's own model
(`BatchPushRequest`, `SyncEventsPage`, and so on), and the model is what the
builder is given. So the bytes the database receives are the bytes the JSON
transport sends - and the contract test proves it by comparing them.

### The refusal is carried, not thrown

A batch the server refused whole is an ANSWER: nothing in it was applied, and
the queued work is still queued. The Protobuf answer carries the refusal, and
the client turns it into the very same error the JSON client throws, through
the same `toAppError()`. If the ingress threw instead, the client could not
tell "the server said no" from "the server was unreachable".

### What is NOT proxied

Device registration. It is a registry API with its own JSON RPC, it is not
part of the document contract, and the ingress proxies the document contract
only. It stays on the JSON transport.

## Rationale

**One codec, because the codec is where the drift would be.** The contract's
meaning lives in its mapping, and a second mapping in a second language is a
second answer to the same question. Sharing the mapping makes "the two
transports are the same transport" a fact of the build rather than a
convention.

**Forwarding the credential, because the database is the authority.** The
schema's authorisation is `auth.uid()` and the policies around it. A
component that decided who the caller was would have to re-implement that
decision, and would be a second authority - the one thing a transport must
not be.

**No service role, because "the ingress is trusted" is not a property a
database can check.** With a service-role key the ingress could answer any
question about any account. Without one, every call it makes is made as the
caller, and the database's grants and policies apply to it exactly as they
apply to the JSON transport.

**The arguments are shared, because the merge reads the arguments.** The
merge, the idempotency cache and the validation are the database's, and they
read a JSON document. If the binary transport's arguments were built
separately, the two would merge differently - and the difference would only
show up as data that lost a conflict on one wire and not on the other.

**No production rollout, because the evidence is not in yet.** #3764 owns the
usage metrics, the support window and the retirement gate. This decision
records the ingress; it does not put it in front of users.

## Consequences

- The binary transport exists end to end, and the JSON transport is untouched
  and still the one the app uses.
- The ingress is a separate deployment: an image, a port and two environment
  variables (`SUPABASE_URL`, `SUPABASE_ANON_KEY`). It has no database
  credential of its own.
- Local development: the service runs against the local Supabase stack the
  way PostgREST does, so the same stack serves both transports. The
  `docs/architecture/local-stack.md` recipe is the one to follow.
- CI: the ingress's own suite runs with no database - the backend is a fake -
  and the two integration suites run against a container when the environment
  provides one: the SQL one against PostgreSQL, and the authorization one
  against PostgreSQL AND a PostgREST (see
  `2026-12-19-the-authorization-boundary-is-proved-against-a-real-postgrest`).
- The ingress is written in Kotlin and shares its codec with the application.
  If the protocol's model ever moves into the reusable `:sync-contract`
  module, the ingress's edge moves with it.
- A caller can reach the database's functions through the ingress, so the
  ingress is part of the authorisation surface. It refuses a request without
  an `Authorization` header before it reads the body.
- Nothing here retires the JSON transport, and nothing here switches the
  client. #3764 owns both.

## Links

- #3756 (this decision)
- #3755 — the contract this ingress speaks
- #3757 — the transport that carries it, and the contract tests
- #3764 — the retirement of the JSON transport
- `sync-ingress/src/main/kotlin/com/singularity/todo/sync/ingress/` — the
  service
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncRpcPayload.kt`
  — the builders both transports use
- `docs/architecture/local-stack.md` — the local stack the ingress runs
  against
- `docs/architecture/sync.md` — how sync works
