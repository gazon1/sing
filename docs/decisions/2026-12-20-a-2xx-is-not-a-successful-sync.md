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

## Idea

One logical operation records exactly one outcome, and that outcome is decided
by what the operation MEANT, not by what the transport saw on the way.

## Decision

1. The outcome vocabulary lives in one place, `SyncTransportMetrics`, and both
   transports use it: `ok`, `rejected`, `malformed`, `failed`, and
   `http_<status>` for an answer that arrived with a non-2xx status.
2. `ok` is recorded after the answer was decoded AND understood. A 2xx on its
   own is not a success.
3. A refused batch is `rejected` on both wires; an answer that cannot be read
   is `malformed` on both; a call that never arrived is `failed` on both.
4. A non-2xx status keeps its status in the outcome: `http_401`, `http_413`,
   `http_503` are three different things, and one `failed` for all of them
   throws away what the dashboard needs.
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
  the same on both wires. One detail is not: a non-2xx answer keeps its status
  in the binary counter (`http_401`, `http_413`, `http_503`), because the
  ingress answers with a status and nothing else, while the JSON transport
  keeps the distinction in the error code it already carries
  (`sync.unauthorized`, `sync.not_found`, `sync.network_failed`,
  `sync.rpc_failed`). Both wires answer the same table; they just answer the
  status row with the vocabulary each of them already had.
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
