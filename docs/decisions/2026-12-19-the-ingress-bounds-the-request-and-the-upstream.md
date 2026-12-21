---
title: "The ingress bounds the body it reads and the upstream it waits for"
date: 2026-12-19
status: accepted
tags: ["sync", "protobuf", "ingress", "security", "reliability"]
issue: 3782
---

# The ingress bounds the body it reads and the upstream it waits for

## Context

The binary ingress is a public door. It reads a Protobuf body, decodes it,
forwards the caller's own credentials to PostgREST, and answers with the
contract's bytes. Two of those steps had no ceiling:

- the body was read with `receive<ByteArray>()`, which holds the whole of it
  in the heap before a single byte is looked at. The `Authorization` check
  does not bound this: it checks that the header is THERE, and a caller can
  present a non-empty header of its own. A caller that streams a body of any
  size could therefore make the service run out of memory, and it never had
  to be a legitimate user to do it;
- the HTTP client was built without a timeout policy and was never closed. A
  database that accepted the connection and then went quiet kept the caller's
  request, the ingress's threads and the client's connection pool alive for
  as long as it liked.

The decision that made the ingress a separate service argued FOR it partly on
these two grounds - a sync batch is the largest thing the protocol sends, and
the edge runtime's body limit and wall-clock budget are both smaller than what
a batch needs. A service that has no limits of its own has not answered that
argument; it has only moved it.

The third thing this decision settles is smaller and quieter: the protocol
version a patch says NOTHING about. The server reads an absent version as a
legacy patch and gives it the oldest version it still accepts, and the
binary mapper was filling the current version in its place - so a legacy
patch on the binary wire claimed to speak the current protocol.

## Idea

- The body is read in chunks, and the reading stops at a limit. A body over
  the limit is refused with 413, and the database is not asked about it.
- The upstream client has finite connect, request and socket timeouts, and it
  is closed when the service stops.
- The transport does not retry. The retry belongs to the sync engine and to
  the idempotency the database keeps.
- A patch that says nothing about its version keeps saying nothing, all the
  way to the arguments the database reads.
- A request the protocol's own model refuses is refused as 400, and the
  database is not asked about it: the mistake is in the request, not in the
  thing behind the door.

## Decision

### The body is bounded at four megabytes

`MAX_REQUEST_BODY_BYTES` is 4 MiB, in one place, in `SyncIngressRoutes.kt`.

The limit is read in two ways, because a declared length is a claim and a
claim can be a lie:

- a `Content-Length` above the limit is refused before the body is read at
  all;
- the bytes that were really read are counted as well, so a chunked request
  - one with no length at all - is stopped by the counter.

An over-sized body is answered with **413** and never reaches the database:
the body is not decoded, so nothing in it can be applied, and asking would
only spend the database's time. The body is never logged.

Four megabytes is the size of an ordinary batch with room to spare. The
client sends at most `PUSH_BATCH_SIZE` (100) patches in one push, and a patch
carries one document's fields - a note, a task and their fields are
kilobytes, not megabytes. The pull, the snapshot and the health requests are
a few bytes each.

### The upstream has finite timeouts, and the client is closed with the service

The client is built with Ktor's own `HttpTimeout` plugin:

| Timeout | Value | What it bounds |
| --- | --- | --- |
| connect | 10 s | the connection to PostgREST |
| request | 30 s | the whole exchange, answer included |
| socket | 30 s | the wait for the next piece of the answer |

The connect and request values are the project's own policy - `NetworkTimeouts`
in `:shared` says 10 s to connect and 30 s for the whole exchange - and the
ingress repeats them because it is a separate service with its own client. The
socket limit is the ingress's own: the shared client has no socket timeout,
and the failure this decision is about is a database that goes quiet.

The client is closed when the application stops, so a replaced service leaves
no connection pool and no threads behind. A timeout is a failed call: it
never becomes a success, and it never becomes a partial application - the
database applies a batch or refuses it whole.

There is no retry. A push may already have been applied on the server when
the answer is lost, and only the server can tell whether it was; the
idempotency table it keeps is what makes a repeated request safe. A
transport that retried on its own would send the same patch twice and hope.

### A patch that says nothing about its version keeps saying nothing

`DeltaPatch.protocolVersion` is nullable, and the binary mapper no longer
fills a version in. The payload builder writes the key only when there is one.

The version of a BATCH is not a thing any more. The contract had a
batch-level `protocol_version` next to the patch's own, and the server never
read it: `sync_batch_apply` checks the version of every patch, so a second
place to state the version could only be a second source of truth - one that
promises a check the server does not do. The field is gone from the contract
and from the model, its number and its name are reserved, and the patch's own
version is the only one there is.

The server has three states, and they are three states:

- the field is **absent** - a legacy patch, which gets the oldest version
  the server still accepts;
- the field carries a **version** - checked against the accepted range;
- the field carries something the server **cannot read** - a request it does
  not understand, refused whole.

A model that cannot say "absent" has to pick one of them, and the pick is
silent. Filling in the current version turns a legacy patch into a patch that
claims the current protocol, and the two are different requests as soon as
the oldest and the current version are not the same number.

The default stays the version this build speaks, so a patch built by the app
still says it, and the JSON transport's arguments do not change by a byte.

### A request the model refuses is a bad request, not a failed backend

The ingress turns the incoming Protobuf into the protocol's own model, and
the model refuses some of what arrives: a patch that names a document type
this build does not know, an operation that says no operation at all, a patch
with no logical clock to merge by. Every one of those is a fact about the
REQUEST - and the answer to a request the model refuses is 400, because the
caller has to change the request. The database is not asked about it: a batch
that carries such a patch is not applied at all, and asking would spend the
database's time on a batch that was never going to be applied.

The refusal is named narrowly. The codec turns the validation errors it
expects - the ones the model itself raises - into 400, and leaves everything
else alone: a failure the backend did not name stays 502, and a cancelled
request stays a cancellation. A blanket "any exception is a bad request" would
hide a real backend failure behind the caller's mistake.

### Every answer is a code, and the list of codes is closed

Everything the ingress says to a caller goes over the wire, and the caller is
whoever sent the request. So the ingress says CODES, and the codes are the
ones `SyncIngressCode` lists - the whole vocabulary of the service's answers
in one place, where a reader can see it:

- `sync.unauthorized` - the request carried no credentials;
- `sync.body_too_large` - the body was over the limit;
- `sync.unreadable_request` - the body was not a message this endpoint
  accepts, or could not be read;
- `sync.unknown_document_type`, `sync.malformed_operation`,
  `sync.patch_without_clock`, `sync.malformed_value` - the four refusals of
  the request, which are the codes the protocol model itself raises;
- `sync.malformed_answer` - the backend answered with something that is not
  the answer this endpoint gives;
- `sync.backend_refused` - the backend answered with a status of its own;
- `sync.backend_failed` - the backend failed in a way the ingress did not
  name;
- `sync.refused` - a refusal whose reason is not one the ingress speaks.

A code that is not on the list is not answered with itself: it becomes
`sync.refused`. The failure is built through a factory that normalizes the
code, so there is no way to build a failure that would answer with something
outside the vocabulary.

The text of an exception is not in that list, and never was. It is not a
vocabulary: it says whatever the failure happened to say - a document type, a
field name, a patch id, a number the caller sent - and it changes with every
line of the code that raised it. Answering with it would make the answer
depend on the inside of the server, and would let a NEW refusal start telling
callers about that inside simply by being new. The text stays in the ingress,
in the cause of the failure.

## Rationale

**The limit is on the ingress, because the ingress is the public door.** The
JSON transport talks to PostgREST, which has a limit of its own; the binary
transport talks to the ingress, and the ingress is the one that has to have
one. A limit that lived in the client would protect the client and nobody
else.

**413 rather than 400, because the request is not malformed.** It is too
large: the caller may send the same request again in smaller pieces, and the
status says which of the two happened.

**The database is not called for a refused body.** A body that was never
decoded cannot be half applied, and a call that cannot succeed is a call the
database should not have to answer.

**Finite timeouts, because a hung upstream is a resource leak with a
timer.** The ingress's resources - the request's coroutine, the client's
connection, the thread the exchange sits on - are held for as long as the
other end is silent. A timeout turns "for ever" into "thirty seconds".

**No retry in the transport.** The decision to repeat a request belongs to
the sync engine, which knows what was queued and what may already have been
applied, and to the database, which keeps the idempotency cache that makes a
repeated request safe.

**The version's absence is preserved, because the server reads it.** The
server already distinguishes the three states; the client was flattening two
of them. The fix is on the client side and it costs one nullable field.

**A refusal of the request is not a failure of the backend.** The status is
what the caller acts on: 400 says the request has to change, 502 says the
service behind the door is unwell. Reporting a request the model refuses as
502 sends the caller to look in the wrong place - and, worse, hides the fact
that the database was never asked at all.

**The answer is a code, because the caller may act on it.** A domain code is
stable, groupable and free of the server's own details; the text of an
exception is none of those. The closed list is what keeps a new refusal from
becoming a new way to say something about the inside of the server: a code
the ingress does not know is answered with the generic one.

**The whole vocabulary, not only the refusals.** A door that answers 401 in
prose and 400 in a code is a door whose answers have to be read one by one to
be understood. One list, one rule - every answer is a code from it - is a
property that can be stated, checked and audited in one place.

## Consequences

- The ingress refuses a body over 4 MiB with 413, and the database is not
  asked about it.
- A database that stops answering ends the call in at most 30 seconds, and
  the call is never sent twice.
- The ingress closes its client when it stops.
- A patch that states no protocol version reaches the database as a patch
  that states no protocol version, and the server's legacy rule applies.
- A client that wants a bigger batch than 4 MiB has to split it. The JSON
  transport is not affected: its limit is PostgREST's.
- The `MAX_REQUEST_BODY_BYTES` number is the ingress's own; it is not a
  protocol constant, and the contract does not carry it.
- A push whose patches the protocol model refuses is answered with 400, and
  the database is not asked about it.
- Every answer the ingress gives is a code from its own list, and never the
  text of an exception.

## Links

- #3782 (this decision), #3756 — the ingress this bounds
- `2026-12-18-the-binary-sync-ingress-is-a-kotlin-service` — the ingress
- `2026-12-18-the-server-enforces-the-protocol-version` — the three states of
  a version
- `sync-ingress/src/main/kotlin/com/singularity/todo/sync/ingress/SyncIngressRoutes.kt`
  — the limit and the bounded read
- `sync-ingress/src/main/kotlin/com/singularity/todo/sync/ingress/Main.kt` —
  the timeouts and the client's lifetime
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncRpcPayload.kt`
  — the arguments the database reads
