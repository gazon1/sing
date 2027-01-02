---
title: 'The transport retries the model call, and the node bounds the attempt'
date: 2027-01-01
status: accepted
supersedes: 2026-12-28-a-node-of-a-workflow-is-bounded-and-only-safe-nodes-are-tried-again
tags: [ai, adk, workflow, reliability]
issue: '#3897'
---

# The transport retries the model call, and the node bounds the attempt

## Context

ADR `2026-12-28-a-node-of-a-workflow-is-bounded-and-only-safe-nodes-are-tried-again.md`
gave every node of a workflow two things: a bound on one attempt, and a retry policy for the
node itself. The retry policy was the app's own classification: a failure that means "not
now" -- the endpoint could not be reached, or it asked the caller to come back -- was
re-classified as transient, and the runtime's engine tried the node again.

That policy sat on top of a retry that was already there. The model call goes through ADK's
OpenAI-compatible integration, and that client retries on its own: it retries an `IOException`,
and it retries the statuses `408`, `409`, `429` and every `5xx`. The two failures the app
classified as transient -- `LlmFailure.Kind.NETWORK` and `LlmFailure.Kind.RATE_LIMITED` -- are
exactly the two the transport retries: the network failure is an `IOException`, and the rate
limit is a `429`.

So one model call in a run could be attempted six times: two node attempts, each of them three
transport attempts. The number was finite, and it was written down, but the second layer was
doing the same work as the first one.

The question this ADR answers is which of the two layers owns the retry.

## Idea

1. One layer owns the retry of a failed model call, and it is the layer that already knows
   what the failure means.
2. The node keeps what the transport cannot give: the bound on one attempt.
3. The node that writes is never tried again, and that stays the app's own rule -- a second
   attempt at a proposal would leave the user two proposals of the same change.

## Decision

**The transport retries the model call. The app bounds the attempt and nothing else.**

### What the policy of a node is now

`core/adk/graph/NodePolicies.kt` holds three bounds and no retry:

| Node | What it does | Bound of one attempt |
|---|---|---|
| `model` | asks the model a question | 60 s |
| `local` | stays inside the app | 30 s |
| `proposal` | creates a proposal the user has yet to decide about | 15 s |

The kind of node is gone as a type. There were four kinds and three of them were in use; the
one that was not -- the node that writes the user's data -- has no node in the app's graphs, so
it had no bound to state.

### The budget of one run

| Layer | How many | Whose |
|---|---|---|
| logical model calls in one run | 1 | the graph |
| transport attempts per model call | 3 -- the call and the two retries the transport allows | ADK's transport |
| **transport attempts in one run** | **3** | |

The transport's budget is ADK's and the app does not configure it: the number of retries it
allows is declared once, in `AdkRetryingModel`, and it is proven over the wire in
`AdkRuntimeTest`, which counts the HTTP requests a failing endpoint receives.

### What did not change

- The user still sees an empty plan when the model cannot be reached, and the caller still
  falls back to a plan of its own.
- The proposal node is still never tried again, and the run still offers the proposal once.
- Every node of every graph is still bounded in time.

## Rationale

The runtime knows how to retry, and the transport knows what a failure means: it reads the
status code and the exception, and it retries the ones that mean "not now". The app's own
classification read the same two facts and then asked the runtime to do the same work again.
That second layer cost a type of failure, a helper that reclassified it, a policy type, and a
table of numbers -- and it multiplied the attempts of a run by two for no gain in reliability:
a network failure that the transport could not fix in three attempts is not fixed by a fourth
one either.

The one retry that stays is the one the transport cannot make. The node that creates a proposal
writes to the user's data, and only the app knows that a second attempt would leave the user
two proposals of the same change. That rule did not live in the transport and does not now.

## Consequences

- The app has no retry engine of its own near a node, and no failure of its own that only the
  runtime's retry list recognises.
- A run that cannot reach the model spends three transport attempts, not six.
- The policy of a node is a bound and nothing else, so `NodePolicy`, `NodeRetry`,
  `TransientNodeFailure` and the helper that reclassified a failure are gone.
- A graph that needs a different budget says so in its own node list rather than in a policy
  table.

## Links

- #3897 — the issue this ADR answers
- #3903 — the first compound operation that runs as a graph
- `docs/decisions/2026-12-28-a-node-of-a-workflow-is-bounded-and-only-safe-nodes-are-tried-again.md`
- `docs/decisions/2026-12-23-typed-adk-graph-workflows.md`
- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/graph/NodePolicies.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/adk/graph/NodePoliciesTest.kt`
