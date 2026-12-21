---
title: A 2xx is not a successful sync
date: 2026-12-20
status: accepted
tags: [sync, observability, protobuf]
review-by: 2027-06-20
---

# A 2xx is not a successful sync

## Context

The two sync transports count themselves, so that #3764 can answer two questions
before the JSON transport may be retired: how much of the traffic is binary, and
how often the binary wire fails. Those numbers are read from the counters, so the
counters have to mean what they say.

The binary client recorded `ok` the moment the HTTP status said 2xx - before the
answer was decoded, and before it was understood. Everything that can go wrong
after the status arrives was therefore counted as a success:

- a `PushResponse` that carries a refusal (the server read the batch and said no);
- an answer this build cannot read (the bytes are there, the meaning is not);
- a `HealthResponse` with `ok = false` (the server said it is not well).

And the failure paths counted a second outcome on top of the first: an answer
that could not be read was counted as `malformed` AFTER the `ok` had been
written, so one operation left two entries in the table.

The JSON client had the opposite habit: it recorded `ok` only after the answer
was read, and a refusal was recorded as `rejected`. So the two wires answered
the same table with two different definitions of success - and a rollout that
compares them was comparing two things that were never the same thing.

The two wires did not agree about the status either. The binary client kept
it in the outcome (`http_401`), because the ingress answers with a status and
nothing else; the JSON client kept it in the error code it already carried
(`sync.unauthorized`), because PostgREST's failure arrives as a classified
failure. So the same refusal was two different rows of the same table, and a
reader could not compare the two wires without knowing which vocabulary each
of them spoke.

## Idea

One logical operation records exactly one outcome, and that outcome is decided
by what the operation MEANT, not by what the transport saw on the way.

## Decision

1. The outcome vocabulary lives in one place, `SyncTransportMetrics`, and both
   transports use it: `ok`, `rejected`, `malformed`, `failed`, and the same
   four with the HTTP status they carried on the end -
   `failed_http_401`, `malformed_http_200`.
2. `ok` is recorded after the answer was decoded AND understood. A 2xx on its
   own is not a success.
3. A refused batch is `rejected` on both wires; an answer that cannot be read
   is `malformed` on both; a call that never arrived is `failed` on both.
4. A non-2xx status keeps its status in the outcome: `failed_http_401`,
   `failed_http_413`, `failed_http_503` are three different things, and one
   `failed` for all of them throws away what the dashboard needs. The status
   is part of the OUTCOME on both wires: the outcome names the category
   (`failed`, `malformed`) and, when the exchange got one, the status it
   carried.
5. A cancellation records nothing: a coroutine that was cancelled is not a
   failed request.
6. One operation, one record. The binary client's counters are written in one
   place - the wrapper around each operation - so an exception cannot produce
   a second outcome for the same operation.

## Rationale

- The counters are evidence. Evidence that counts a refusal as a success is
  worse than no counter: it would tell the rollout that the binary wire is
  healthy while it is refusing batches.
- The two transports have to answer one table. A rollout that reads "the
  binary share" and "the error rate" from two tables with two definitions of
  success cannot decide anything from them.
- The distinction between "the server said no", "the answer was not readable"
  and "the call never arrived" is the difference between a protocol problem, a
  compatibility problem and a network problem. Collapsing them into one
  counter hides which of the three is happening.

## Consequences

- The binary client's counters change shape: a refused batch used to be
  counted as `ok`, and is now `rejected`.
- The JSON client records `malformed` for an answer it cannot read (it used to
  record nothing), and `ok` for a health check that worked (it used to record
  nothing).
- The four operation outcomes - `ok`, `rejected`, `malformed`, `failed` - are
  the same on both wires, and so is the status that may be attached to them.
  The JSON wire reads the status at the seam - where the server's answer is,
  before the answer becomes the public failure - and carries it beside that
  failure; the binary wire reads it off the response it was given. The
  public `TransportException` is not changed: it is the same failure, with the
  same constructors, the same fields and the same meaning it has always had,
  because a metric is not a reason to reshape an error every caller reads.
  An answer that ARRIVED and could not be read is `malformed_http_200` on the
  JSON wire: PostgREST answers a function call with `200`, and the SDK hands
  the body over only for an answer that arrived - so an answer this transport
  read is an answer that carried `200`. A refusal's status is the one the
  server answered with, read at the seam; it is not assumed.
  A call that never arrived names no status on either wire - `failed` and not
  `failed_http_0` - because there was no answer to name. A timeout is such a
  call: it is a failure of the exchange, and not a cancellation, so it is
  counted as `failed`.
- The outcome names changed shape: a refusal with a status used to be counted
  as `http_401` and is now counted as `failed_http_401`, so that the category
  is in the name and a reader does not have to know that an `http_` prefix
  means "failed". The counters the rollout reads have not shipped yet, and
  the JSON wire's error codes (`sync.unauthorized`, `sync.not_found`,
  `sync.network_failed`, `sync.rpc_failed`) are unchanged - they are what the
  crash reporter groups by, and the status is a second, finer answer to a
  different question.
- `SyncTransportOutcomeTest` drives both clients through the same situations
  and asserts the same outcome names, so the two wires cannot drift apart
  without a test failing.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/binary/SyncTransportMetrics.kt`
  — the vocabulary.
- `shared/src/commonTest/kotlin/com/singularity/todo/core/sync/SyncTransportOutcomeTest.kt`
  — the two wires, side by side.
- `docs/decisions/2026-12-18-the-protobuf-transport-is-a-second-wire.md` — why the
  two transports share one server-side path, and why they have to answer one
  table.
