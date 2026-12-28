---
title: "The request carries the token the lease was captured with"
date: 2026-12-27
status: accepted
tags: [sync, auth, lease, transport, adapter]
epic: "#3744"
issue: "#3988"
---

# The request carries the token the lease was captured with

> Execution record for #3988. It fixes where the credentials of a sync request come from, and it
> records the API boundary that had to change for the request to be bound to one account.

## Context

The published Sync Engine hands the transport a `SyncScopeLease` it captured at the start of a
cycle. The consumer adapter owns the credentials, and the two have to agree: the request that
carries the lease's work has to be sent as the account the lease was minted for.

The naive shape is a check followed by a lookup - validate the lease, then read the session that is
current now - and it has a window in it. Between the validation and the lookup the account may
switch, and the request then goes out under the old lease with the new account's token. The request
is well formed, the server accepts it, and one account's work is written as another account's.

The account switch is not an exotic event: it is the `OwnerScopedEraser`, which rotates the owner
incarnation in the same transaction as the erase, and the session publisher, which swaps the
current `Session.SignedIn` for another one.

The available credential path was the Supabase SDK. Its `Postgrest.rpc(function, params)` takes no
token: the bearer header is put on the request by the API layer, from the auth plugin's **current**
session, at the moment the request is dispatched (`AuthenticatedSupabaseApi` ->
`ResolveAccessToken.resolve` -> Ktor's default headers). The SDK therefore answers the question
"whoever is signed in now", which is the wrong question for a request that belongs to a lease.

## Idea

The credentials of a request are captured once, together with the lease they belong to, and the
request carries exactly what was captured - nothing is resolved a second time at dispatch.

## Decision

1. **The session is read once, and the read does not suspend.** `AccountBoundSyncSessionSource`
   takes a `() -> Session?` and reads it exactly once per capture. The app publishes the session as
   one value, and a value read whole cannot be seen half-applied.
2. **The capture has three steps, in this order: read the session, validate the lease, compare the
   accounts.** The read comes first because it is the step that must not be interrupted. The
   validation is the lease's liveness, which talks to the database and can be resumed after a
   switch. The comparison is the only place where "whose work is this" and "whose credentials are
   these" meet, and it compares two immutable values.
3. **A switch before the capture is a refusal; a switch after the capture is not.** A switch before
   the capture is seen by the read or by the validation, and the capture returns nothing - a
   refusal is a request that never went out. A switch after the capture leaves the captured token
   in the request, and the request is then the old account's, which is exactly what the lease says
   it is. There is no third outcome, because the credentials are never resolved twice.
4. **The liveness of a lease is a port, and the database answers it.** `LeaseLiveness` asks one
   question - "is this lease still the live lease of its scope" - and `RoomLeaseLiveness` answers it
   through `SyncScopeLeaseIssuer`, which compares the lease with the incarnation rows the app
   already keeps. No new table, no new column, no schema change.
5. **The wire is spoken over the project's own HTTP client.** `KtorSyncSessionRpc` posts to
   `{project}/rest/v1/rpc/{function}` with the `apikey` header and the bearer token of the captured
   session. The token is a header this class writes, and no plugin can replace it.
6. **No lock is held across the network.** The capture is atomic with respect to the account switch
   because it resolves the credentials once; the switch itself is not blocked while a request is in
   flight, because holding a lock there would block the sign-out of the very account the request
   belongs to.

## Rationale

- **Why not the SDK with an `Authorization` header in the request builder?** It would work in
  practice - Ktor's default headers are merged with the request's own, and the request's own wins -
  but it is a bet on the merge semantics of one HTTP library version, and it leaves the SDK's
  mutable-session lookup, its token refresh and its "signed out" throw in the dispatch path. The
  guarantee under test is that the request carries the captured token and nothing else; the SDK
  path cannot make that true, because the SDK always resolves a session of its own.
- **Why not a new auth abstraction or a new dependency?** #3988 forbids both without approval, and
  the boundary that had to change is narrower than an auth abstraction: it is the one call that
  sends the request. Speaking PostgREST over the client's own HTTP client changes no API of the
  application, adds no dependency and keeps the RPC names and payload builders the app already
  uses.
- **Why read the session before validating the lease?** The two orders are both safe against a
  switch, and both are refused by the comparison. The read is first because it cannot suspend, so
  the session it produced is a whole value, while the validation resumes across a switch and has
  to be re-judged by the comparison afterwards.
- **Why does the capture refuse rather than throw?** The transport port answers "which session
  belongs to this lease", and "none" is a legitimate answer: a stale lease is not an error of the
  request, it is the absence of one. The engine's own stale-lease error is raised by the transport
  on that absence, before the client is touched.

## Consequences

- The Supabase SDK is no longer on the path of the engine's transport. The project's address and
  key are read per request, the same way the binary ingress address is, so a request that finds no
  project does not go out.
- The transport's failures keep the application's vocabulary: a refused identity is
  `sync.unauthorized`, a refused call is `sync.rpc_failed`, and a missing project is
  `sync.not_configured`.
- The adapter is not wired into the application yet: the composition root is #3751. The three new
  symbols carry exemption rows in `scripts/find-unwired-surfaces-baseline.txt` until then.
- The guarantee is proved by tests, not by prose: the tests assert which token the fake client
  received, and the race tests are staged with barriers the test opens itself.

## Links

- #3988 - bind transport requests to the captured scope lease and auth session
- #4001 - the Supabase transport adapter in `:shared`
- #3751 - the application composition root
- ADR `2026-12-26-the-room-sync-engine-adapter-reuses-the-apps-tables.md` - the lease and the
  incarnation rows it is made of
- `docs/architecture/sync.md` - the transport section
