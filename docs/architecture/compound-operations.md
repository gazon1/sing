# Compound operations

> **Reference, not a procedure.** This describes the compound operations the app
> runs and what the user gets from them. It goes stale whenever the code
> changes, so a change to an operation updates this file in the same commit.

## What a compound operation is

A **compound operation** is one thing the assistant does that is made of
several ordered steps, where a later step depends on what an earlier one found.
"Break this task into sub-tasks" is one: ask the model for a plan, and then
propose every sub-task of that plan — and a task with no plan has nothing to
propose.

Most of the assistant's tools are *not* compound. "Improve this title" is one
request, and a tool is the right shape for it. The operations listed here are
the ones whose shape is a chain with a decision in it, and they run as a graph
of typed nodes behind the agent runtime (ADR
`2026-12-23-typed-adk-graph-workflows.md`).

## The one operation there is

**Breaking a task into sub-tasks** — the tool `decompose_and_create`.

| Step | What it does |
|---|---|
| plan | asks the model for a plan of sub-tasks and reads the answer |
| decide | routes on what the plan found: sub-tasks, or none |
| propose | puts every sub-task of the plan into one proposal |
| report | answers in the app's own vocabulary |

The tool the model calls is the *edge* of the operation, not the operation: it
asks the operation to run and reports what it produced. The operation itself
is named by a port the app owns
(`feature/ai/decomposition/TaskDecompositionWorkflow.kt`), and the graph that
carries it out lives next to the runtime
(`core/adk/graph/AdkTaskDecompositionWorkflow.kt`).

The request crosses into the graph as the JSON of the run's message: the run
starts from a message, and one format for it is enough. The request is read
back out of that message by the plan step, and a message that is not a request
fails the run rather than being guessed at. What the model answers is read in
the same JSON, with a plain-text answer read line by line — the format the
tool has always accepted.

## What the user gets

A **proposal**, and nothing else. The sub-tasks are proposed, never created:
the user reads them, keeps the ones they want, and turns down the rest. The
graph cannot apply a proposal — the port that applies one is not in its reach,
the same rule the chat agent obeys (ADR `2026-10-02-ai-proposal-confirmation.md`).

The proposal holds one item per sub-task, so a plan of five sub-tasks is five
decisions and not one. A plan of more than twenty sub-tasks is cut at twenty,
and the cut is reported rather than hidden.

## What happens when it fails

| What happened | What the user gets |
|---|---|
| the model could not be reached | no proposal, and the assistant falls back to a plan of its own |
| the model named no sub-tasks | no proposal, and the assistant is told there is nothing to propose |
| the priority of the request does not read | no proposal, and the reason why |
| the proposal could not be stored | no proposal, and the reason why |
| the store failed after it wrote the proposal | the proposal, and the assistant is told what was proposed |
| the run failed after the proposal was stored | the proposal, and the assistant is told what was proposed |
| the run was cancelled before the proposal was stored | nothing at all — a stop is not an empty plan |
| the run was cancelled after the proposal was stored | nothing at all, and the proposal stays where it is |

The first four are the answers the tool has always given, and they are the
answers the assistant's fallback is written against.

Four promises are worth telling apart, because they are four different ones:

1. **No half-applied tasks.** The graph never creates a task: a task appears
   only when the user confirms a proposal. A run that fails leaves the user's
   list of tasks exactly as it was.
2. **The proposal is stored in one piece.** The proposal and its changes are
   written in one transaction, so a proposal is either there in full or not
   there at all.
3. **A proposal that was stored stays.** The result that says "the proposal is
   there" is recorded the moment the proposal is stored, and not at the end of
   the run. A run that fails afterwards does not take the proposal back and does
   not answer that there is nothing to propose: the user already holds the
   proposal, and the assistant is told about it. The write and the answer about
   it are two moments, and the store may fail between them: the id of the
   proposal is known before the write, so a store that fails to answer is asked
   what it holds, and a proposal that is there is not reported as missing.
4. **A stop is a stop.** A cancelled run answers nothing at all, before the
   proposal was stored and after it. A cancellation is never turned into an
   empty plan, and it is not a rollback of what the run has already proposed.

## What is guaranteed, and what is not

The run's own memory is the run's own. The result that says "the proposal is
there" is held in the run, and it is gone when the run is — so it keeps a
second attempt inside one run from proposing twice, and it keeps a failure or
a stop after the write from taking the proposal back. It is not a persistent
idempotency record, and it does not pretend to be one.

What the store answers is the part that outlives a run:

- the proposal and its changes are written in one transaction, so a proposal is
  either there in full or not there at all;
- the same proposal written twice holds one set of changes — a change that is
  already there is not written a second time — so a repeated *write* cannot
  duplicate what the user is asked to decide about;
- a write that failed to answer is asked again by the id of the proposal, which
  is known before the write: a proposal that is there is not reported as
  missing.

What is **not** guaranteed is stated as plainly: two runs of the operation are
two proposals. A second run — after a restart, or at the same time as the first
— names its own proposal, and the user decides about both of them. The app has
no exactly-once contract for the operation, and none is claimed: the operation
proposes, and a proposal is a thing the user can turn down.

## How long it may take, and who tries it again

Every step is bounded in time:

| Step | Attempt |
|---|---|
| plan | 60 s |
| decide | 30 s |
| propose | 15 s |
| report | 30 s |

The app has no retry of its own above that. A failed model call is tried
again by the transport it goes through: one call and the two retries ADK's
OpenAI-compatible integration allows, so three transport attempts at most in a
run. The number is ADK's — the app declares it once, in
`core/adk/AdkRetryingModel.kt`, and it is proven over the wire in
`AdkRuntimeTest`. The bounds of the steps are the app's, in
`core/adk/graph/NodePolicies.kt`.

The one step that is never tried again is the one that writes: a second
attempt at a proposal would leave the user two proposals of the same change,
and the app has no idempotency contract for that. The reasoning is in ADR
`2027-01-01-the-transport-retries-the-model-call-and-the-node-bounds-it.md`.

## Where the code is

| File | What it holds |
|---|---|
| `feature/ai/decomposition/TaskDecompositionWorkflow.kt` | the app's port: the request in, the outcome out |
| `feature/ai/tools/DecomposeAndCreateTool.kt` | the edge the model reaches |
| `core/adk/graph/AdkTaskDecompositionWorkflow.kt` | the graph, and the ports its nodes call |
| `core/adk/graph/DecompositionPlan.kt` | the plan, and the pure reading of the model's answer |
| `core/adk/graph/NodePolicies.kt` | how long one attempt of a node may run |
| `core/adk/AdkRunAssembly.kt` | the run: the runner, the session, the invocation |
