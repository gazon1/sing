---
title: "The authorization boundary is proved against a real PostgREST"
date: 2026-12-19
status: accepted
tags: ["sync", "protobuf", "ingress", "authorization", "testing"]
issue: 3756
---

# The authorization boundary is proved against a real PostgREST

## Context

The binary ingress forwards the caller's `Authorization` header to PostgREST
verbatim. Everything the product believes about authorization rests on that:
the server turns the token into a database role, the role's `auth.uid()` is
the caller, and the row-level policies and the sync functions read that
`auth.uid()`.

The integration suite that was supposed to prove this reached the database
over JDBC and set the caller's claim BY HAND:

```sql
select set_config('request.jwt.claim.sub', ?, false)
```

That statement makes the database behave as if the caller had been
authenticated, so the suite could check what the SQL does with a caller. What
it could NOT check is the part that decides the caller: nothing in that suite
verified a token, derived a role from one, or asked the server whether the
token was acceptable at all. The suite proved a part of the stack and was
read as a proof of the whole of it.

The consequence is not a bug in the ingress - the ingress may well be
correct. The consequence is that the authorization claim of #3756 was never
tested, and an untested claim is a comment.

## Idea

- The authorization boundary is proved where it actually lives: at the server
  that verifies the token.
- The proof uses a REAL PostgREST and REAL signed tokens: a token the server
  accepts, a token signed with another secret, and a token without an
  identity.
- The two wires are compared against each other: the same account over JSON
  and over Protobuf must see the same account, the same rights and the same
  server state.
- The SQL suite stays, and it stays honest about what it is: a suite about
  SQL, not about tokens.

## Decision

### Two suites, two claims

`:sync-integration` has two tasks, and each one runs only its own suite:

- `integrationTest` (needs `-Psync.postgres.dsn=…`) - the SQL invariants:
  merge, idempotency, the shape of the answers. It reaches the functions
  over JDBC and says so.
- `postgrestIntegrationTest` (needs the DSN, `-Psync.postgrest.url=…` and
  `-Psync.postgrest.jwt.secret=…`) - the authorization boundary: who the
  server thinks the caller is, and what that caller may do.

Neither task skips. A suite whose prerequisites are missing FAILS: a suite
that quietly did not run is a suite that proved nothing, and that is the one
thing this module must not do.

### The tokens are real, and one of them is refused

The suite signs its own tokens with the secret PostgREST verifies with, and
sends three kinds: a token with the caller's account, a token signed with a
different secret, and a token with no account in it. The second and the third
must be refused by the SERVER, with its own answer - and the suite checks the
status the server returned, not a message the suite wrote itself.

A suite that only ever sends tokens the server accepts has not shown that the
server checks them.

### The publishable key carries no identity

Every request in the suite carries the anon (publishable) key as its
`apikey`, and the caller's token in `Authorization`. The account the server
acts as is therefore the account the `Authorization` header names, and the
key says nothing about who that is. This is also how the ingress is built: it
holds the publishable key and forwards the caller's header untouched, and it
holds no service-role key at all.

### The same account, the same rights, on both wires

The suite pushes over JSON and pulls over Protobuf with the same token, and
then the other way round, and compares. It also asks the server who it is
(`sync_health`) over both wires, and compares the account the server names.

### The account cannot be named in the request

The request carries no owner - the owner is the server's reading of the
token. The suite pushes a patch that TRIES to name one, and checks that the
row did not move into somebody else's account.

### The policies are proved with the table in reach

The repository's migration revokes the sync tables from `authenticated`: the
tables are reachable only through the sync functions. That is stricter than
the row-level policies, and it would make a direct read prove nothing - a
stranger would be refused by a missing privilege, not by a policy.

So the suite gives the table privilege back for the length of that one proof
and takes it away again right after it. What is proved is the policy: with the
table in reach, the owner sees their own row, the stranger sees none, and the
stranger cannot write a row that names somebody else's owner.

### Every run writes rows of its own

The table's primary key is the entity id ALONE, so a row an earlier run left
behind collides with this one's and the write is refused - a refusal that says
nothing about the transport and everything about the database's history. Both
suites therefore put a tag of their own on every entity id they write, and a
run no longer leans on what the previous run did or did not clean up.

## Rationale

**A claim about the server has to be asked of the server.** The question
"who is the caller" is answered by the token's verification and by the
database's role - neither of which exists in a JDBC connection that sets a
claim by hand.

**Two suites, because they prove two different things.** A suite that proves
the SQL and is read as a proof of the tokens is worse than no suite: it looks
like coverage. Two suites with two claims can each be read for what it says.

**A refused token is part of the proof.** The interesting question is not only
"does a good token work" but "does a bad token fail". A suite that only
sends good tokens cannot tell a server that checks from a server that does
not.

**The privilege is taken back.** The database a suite runs against is left as
the migration left it, so the suite cannot make the next run pass by leaving
the database wider than the product is.

**The run does not inherit the database's history.** A suite that fails on a
row somebody else left behind is a flaky suite, and a flaky suite is a suite
whose green run means nothing.

## Consequences

- The authorization claim of #3756 is now tested where it is made.
- The suite needs a PostgREST and a PostgreSQL, named on the command line,
  and it fails without them. That is the price of a proof that is not a
  simulation.
- The suites are not wired into CI: CI has neither a PostgREST nor a database
  for them, and a suite that runs without its prerequisites would prove
  nothing. The gap between the ADR's wording and the code is recorded in the
  specification's table of discrepancies.
- The SQL suite keeps its JDBC backend and its claim: it is a suite about SQL.
- Nothing about the server changed: the same functions, the same policies,
  the same `auth.uid()`. The suite installs the PLATFORM's part (the API
  roles, the identity function, the usage of the public schema) and nothing
  else - the privileges on the sync tables and functions are the repository's
  own, and the migrations say them.

## Links

- #3756 (this decision)
- #3755 — the contract the binary wire speaks
- `specs/018-protobuf-sync-transport/spec.md` — FR-022, the authorization
  requirement this suite answers
- `sync-integration/src/test/kotlin/com/singularity/todo/sync/integration/PostgrestAuthorizationIntegrationTest.kt`
  — the authorization proof
- `sync-integration/src/test/kotlin/com/singularity/todo/sync/integration/PostgresSyncTransportIntegrationTest.kt`
  — the SQL proof, and the claim it does not make
- `sync-ingress/src/main/kotlin/com/singularity/todo/sync/ingress/PostgrestAuthenticatedSyncRpc.kt`
  — the forwarding, verbatim
- `docs/decisions/2026-12-18-the-binary-sync-ingress-is-a-kotlin-service.md`
  — the ingress itself
