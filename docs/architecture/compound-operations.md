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
   proposal, and the assistant is told about it.
4. **A stop is a stop.** A cancelled run answers nothing at all, before the
   proposal was stored and after it. A cancellation is never turned into an
   empty plan, and it is not a rollback of what the run has already proposed.

## How long it may take, and how often it is tried again

Every step is bounded in time, and only the steps that may safely be tried
again are:

| Step | Attempt | Tried again? |
|---|---|---|
| plan | 60 s | yes — a question that was not answered leaves nothing behind |
| decide | 30 s | yes — a second read changes nothing |
| propose | 15 s | **no** — a second attempt would leave two proposals of the same change |
| report | 30 s | yes |

One run asks the model at most twice, and the transport tries each call at
most three times: six transport attempts at most, and no more. The two halves
of that budget live in two places: the node's own budget is the app's policy
(`core/adk/graph/NodePolicy.kt`), and the transport's budget is ADK's — the app
declares it once, in `core/adk/AdkRetryingModel.kt`, and it is proven over the
wire in `AdkRuntimeTest`. The reasoning is in ADR
`2026-12-28-a-node-of-a-workflow-is-bounded-and-only-safe-nodes-are-tried-again.md`.

## Where the code is

| File | What it holds |
|---|---|
| `feature/ai/decomposition/TaskDecompositionWorkflow.kt` | the app's port: the request in, the outcome out |
| `feature/ai/tools/DecomposeAndCreateTool.kt` | the edge the model reaches |
| `core/adk/graph/AdkTaskDecompositionWorkflow.kt` | the graph, and the ports its nodes call |
| `core/adk/graph/NodePolicy.kt` | what may be tried again, and the budget of a run |
| `core/adk/AdkRunAssembly.kt` | the run: the runner, the session, the invocation |
