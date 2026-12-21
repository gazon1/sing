---
title: "The application syncs over the binary wire, and the ingress address is part of the project configuration"
date: 2026-12-18
status: accepted
tags: ["sync", "protobuf", "ingress", "architecture", "rollout"]
issue: 3782
---

# The application syncs over the binary wire, and the ingress address is part of the project configuration

## Context

The binary transport exists end to end: the contract (`sync.v1`), the client
transport in the application, the ingress that decodes it, and the shared
server-side logic both wires use. What is missing is the last step — the
application still speaks JSON to the server, because there is nothing to
speak Protobuf to.

The application is not tied to one Supabase project. The project URL and the
anon key are part of the user's own configuration: the user signs in to a
server, and the app talks to that server. The binary ingress is a separate
deployment next to that server — a Kotlin service that owns no database
credential and forwards the caller's own token (see
`2026-12-18-the-binary-sync-ingress-is-a-kotlin-service.md`). So the app
cannot know the ingress address up front: it is one address per project, and
the app learns it the same way it learns the project URL.

Two transports in one client is a fork in the road, and the fork has to be
decided per request, not per build: a user whose project has no ingress must
still sync.

## Idea

- The ingress address lives beside the project URL and the anon key, in the
  project's own configuration.
- The sync client asks, before every call, whether the project has an ingress
  address. Protobuf when it does, JSON when it does not.
- The server is not touched: the ingress is the only thing that speaks
  Protobuf, and it forwards to the same JSON-RPC backend as before.

## Decision

### The ingress address is a project setting

`SupabaseConfig` grows a third field: the ingress URL. It is stored with the
project URL and the anon key, is empty by default, and is cleared when the
user empties the field. An empty address means "this project has no binary
ingress" — it is not an error and it is not a misconfiguration, it is the
ordinary state of every project that has not deployed an ingress yet.

The user sets it in the same server-configuration form where the project URL
and the anon key are set, under its own optional field.

### The transport is chosen per request

The sync client the rest of the app sees is a router. Before each call it asks
the ingress provider for the address of the current project:

- an address is configured → the call goes over Protobuf to the ingress;
- no address → the call goes over JSON to the server, exactly as before.

Nothing else in the application knows which wire was used, and the two clients
stay interchangeable behind the router.

### Clearing the address is the rollback

There is no feature flag and no switch: the address itself is the switch. A
user (or an operator acting for a project) clears the field and the app is
back on JSON immediately, without a reinstall and without a server-side
change. This is the rollback path FR-015 asks for, and it needs no second
mechanism to exist for it to work.

### The device registry stays on JSON

Device registration is not part of the document contract: it has its own JSON
RPC, its own table and its own semantics. The ingress proxies the document
contract only. A device registration that travelled over the binary wire
would be a second contract to keep in step with the first one, for no gain.

### The server is not touched

Nothing on the Supabase side changes. The ingress decodes the binary message,
builds the same arguments the JSON transport builds, and calls the same
functions in the same database. The database's merge, its idempotency cache
and its validation stay where they are. This is what keeps the two wires
equal: they meet in the same server logic, not in two implementations of it.

### The JSON client is not deleted yet

The end state of the feature is one wire: the JSON client is removed and the
application talks Protobuf only. That step is not taken in this change, and
the reason is not caution but arithmetic — the ingress is not deployed
anywhere yet, so deleting the JSON client would leave every user without
sync. The removal is now guarded by a gate instead of by memory:

`scripts/check-sync-json-removal.py` reads `config/sync-rollout-state.json`
and fails the build if the JSON sync client is gone while the Protobuf traffic
share is below 0.99, the Protobuf failure rate is above 0.01, or the support
window for the old clients has not ended. A missing number is a failed number.
The gate runs in CI and in the local check suite, so the removal cannot happen
by accident — it happens when the numbers in the state file say so.

## Rationale

**The address belongs to the project, because the ingress belongs to the
project.** The ingress is a deployment next to a Supabase project, with its
own address and its own lifecycle. An application that hard-coded one address
would work for one project and silently fail for every other — and would
break the moment the ingress moved.

**Routing per request, because the project may have no ingress.** The
alternative — one transport chosen once, at startup — would make the
no-ingress case an error path. Asking before each call keeps both cases on
the same path, and the answer is cheap: it is one read of the project
configuration.

**The address is the switch, because a second switch is a second source of
truth.** A feature flag next to the address would let the two disagree, and
the flag would win. One knob, one meaning.

**The device registry stays on JSON, because it is a different contract.**
The ingress proxies the document contract. Widening it to a second contract
means a second thing to keep compatible, for no user-visible gain.

**The server is not touched, because the server is the authority.** The
database decides who a request belongs to, whether it is valid, and whether
it was already applied. A transport that moved any of those decisions to the
client side would be a second sync engine, and the drift between the two
engines would be visible only as data that lost a conflict on one wire.

**The JSON client stays until the numbers say otherwise.** The alternative —
deleting it now — trades a working fallback for a tidier tree, and the
tidiness is bought with the user's ability to sync at all.

## Consequences

- The application speaks Protobuf whenever the project has an ingress, and
  JSON otherwise. Both wires reach the same server-side logic.
- The project configuration carries a third value. Anything that reads or
  writes the server configuration must carry it too — the login form, the
  configuration storage, and the tests around them.
- The transport metrics record which wire was used and how it ended, so the
  numbers the removal gate needs can be collected.
- The removal gate is part of CI. It is green today, and it turns red the
  moment the JSON client is deleted without the rollout state justifying it.
- The JSON client is still in the tree. Removing it is a separate, guarded
  step that waits for the ingress to be deployed and for #3764's support
  window to end.

## Links

- #3782 (this decision)
- #3756 — the ingress service
- #3755 — the contract
- #3757 — the transport
- #3764 — the metrics, the support window and the retirement gate
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/binary/RoutingSyncApiClient.kt`
  — the router
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/binary/SyncIngressProvider.kt`
  — where the address comes from
- `scripts/check-sync-json-removal.py` — the removal gate
- `config/sync-rollout-state.json` — the state the gate reads
- `docs/architecture/sync.md` — how sync works
