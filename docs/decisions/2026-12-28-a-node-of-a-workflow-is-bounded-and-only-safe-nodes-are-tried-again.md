---
title: 'A node of a workflow is bounded, and only the nodes that may safely be tried again are'
date: 2026-12-28
status: superseded
superseded-by: 2027-01-01-the-transport-retries-the-model-call-and-the-node-bounds-it
tags: [ai, adk, kmp, workflow, reliability]
issue: '#3897'
---

# A node of a workflow is bounded, and only the nodes that may safely be tried again are

> **Superseded** by
> `2027-01-01-the-transport-retries-the-model-call-and-the-node-bounds-it.md`: the app's own
> retry of a failed model call duplicated the retry the transport already makes, and the node
> keeps the bound alone.

## Context

ADK's workflow nodes carry a configuration: how long one attempt of the node may
run, and how the node is tried again when it fails. The runtime enforces both —
an attempt that runs out of time is stopped, and a node that may be retried is
retried by the runtime's own engine.

The runtime knows *how* to retry. It does not know *what* may be retried: only
the app knows that a second read of a task changes nothing, and that a second
attempt at proposing the same change leaves the user holding two proposals of
the same thing.

Nothing in the app set that configuration, because nothing in the app ran a
graph. A node without a timeout waits forever; a node without a retry policy is
never tried again, even when the failure was the kind that a second try fixes.
Both are the wrong defaults for an operation that reaches the network.

The question #3897 asked was what the policy of a node should be: which nodes
may be tried again, how long an attempt may run, and how much a single run may
cost in the worst case.

## Idea

1. The classification of a node is the app's: it follows from what the node does
   to the user's data.
2. The policy is written down once, per kind of node, and the runtime does the
   trying.
3. The worst case of one run is a number, and the number is written down too.

## Decision

### The kinds of node

`core/adk/graph/NodePolicy.kt` names four kinds:

| Kind | What it does | May be tried again | Attempt |
|---|---|---|---|
| `READ_ONLY` | reads something, changes nothing | **yes** | 30 s, two attempts |
| `MODEL` | asks the model a question | **yes** | 60 s, two attempts |
| `PROPOSAL` | creates a proposal the user has yet to decide about | **no** | 15 s, one attempt |
| `SIDE_EFFECTING` | writes the user's data | **no** | 15 s, one attempt |

The rule behind the table: *a second attempt may only happen when the first one
left nothing behind.* A read leaves nothing, and a question that was not
answered leaves nothing. A proposal leaves a proposal, and a write leaves a
write — and the app has no idempotency contract for either, so a second attempt
would be a second change the user has to turn down.

The proposal row is the load-bearing one. It is the row where a retry would
duplicate something the *user* sees, and where the app cannot make the second
attempt idempotent without inventing an idempotency contract the proposal
domain does not have. So the retry is off, and the node that proposes is the
node that runs once.

### Which failures are tried again

The runtime retries a node when the failure matches its retry list. The app
decides what is in that list, and the list is two entries long:

- `TransientNodeFailure` — the app's own classification of a failure that
  means "not now": the endpoint could not be reached (`LlmFailure.Kind.NETWORK`),
  or it asked the caller to come back (`LlmFailure.Kind.RATE_LIMITED`). The
  classification happens in the app, at the port, and the failure travels on as
  a type the runtime recognises.
- `NodeTimeoutException` — the runtime's own: an attempt that ran out of time
  is a failure of the *attempt*, not of the operation.

Everything else is a failure that means "not ever" — a refused key, a refused
request — and it travels on as itself, so the runtime does not retry it. The
run ends, and the operation answers what it always answered when the model
could not be reached.

### The budget of one run

The layers multiply into a number, and the number is finite:

| Layer | How many |
|---|---|
| logical model calls in one run | 1 — the graph asks the model once |
| attempts of the node that asks it | 2 — one try and one retry |
| transport attempts per model call | 3 — the call and the two retries the transport allows |
| **transport attempts in one run** | **6** |

The two halves of the budget are owned by two different layers, and each is
checked where it lives. The node's budget is the app's own policy, and
`NodePolicyTest` is where it is checked. The transport's budget is ADK's, and the
app does not configure it: the number of retries it allows is declared once, in
`AdkRetryingModel`, and `AdkRuntimeTest` proves it over the wire by counting the
HTTP requests a failing endpoint receives. The six is therefore a number the
code produces, and not a number a test repeats.

The budget does not grow with the number of nodes: only the node that asks the
model retries, and only the transport retries under it.

The waits between the attempts are bounded too (200 ms and 500 ms at the start,
doubling, capped at 1 s and 2 s), and the randomness in them is off: a run of
the same workflow has to behave the same way every time, or a test of it proves
nothing.

## Rationale

The classification is in the app because the question "may this be tried again"
is a question about the user's data, and only the app knows what the node does
to it. The runtime is a good engine and a bad judge: it can retry, but it
cannot know that a second proposal is a second change.

The policy is data rather than code because the policy has to be *read*. A
reviewer, and the person debugging a run at 2 a.m., both need to see which
nodes retry and which do not without reading the node bodies. One table, one
place, one set of numbers.

Bounding the attempt is not only about the user's patience. A workflow that
retries without a bound is a workflow whose cost is a function of how long the
endpoint is down, and the app's other work — the chat turn, the sync — competes
for the same device.

The timeout is a property of the *attempt*, and it is set per kind of node
rather than globally, because the kinds differ by an order of magnitude: a
question to a model takes longer than a read, and a proposal takes less time
than either.

## Consequences

- Every node of every graph has a finite attempt and a finite wait. A node
  without a policy is a bug the compiler cannot catch, so the graph builds its
  nodes from `NodePolicies` and nothing else.
- A proposal is offered once. A run that fails after the proposal leaves the
  proposal in place, and the user decides about it as usual — a failed run does
  not undo what it already proposed. The run says so too: the result that names the
  proposal is recorded when the proposal is stored, so a run that fails afterwards
  answers with the proposal instead of with an empty plan.
- A run that is cancelled is not retried: the runtime does not retry a
  cancellation, and a cancelled run answers nothing at all rather than an
  empty plan. A stop is not a failure to work around, and it is not a rollback:
  a proposal that was stored before the stop stays where it is.
- The policies are the app's, so a graph that needs a different budget says so
  in its own node list rather than in the runtime.

## Links

- #3897 — the issue this ADR answers
- #3903 — the first compound operation that runs as a graph
- `docs/decisions/2026-12-23-typed-adk-graph-workflows.md`
- `docs/decisions/2026-10-02-ai-proposal-confirmation.md`
- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/graph/NodePolicy.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/adk/graph/NodePolicyTest.kt`
