---
title: 'The decomposition of a task runs as a graph of typed nodes'
date: 2026-12-28
status: accepted
tags: [ai, adk, kmp, workflow, proposals]
issue: '#3903'
---

# The decomposition of a task runs as a graph of typed nodes

## Context

ADR `2026-12-23-typed-adk-graph-workflows.md` proved that ADK's graph API is
mature enough to own a compound operation, and it named the shape such an
operation has to have: an ordered chain with a decision in it. It also said
plainly that a graph is *not* the answer for every operation — for a single
request the tool is the answer, for a domain operation a use case is.

What was left open was the other half: which real operation of the app becomes
the first graph, and what the boundary between the app and the graph looks like
when the graph is not a prototype.

The app's AI tools are the candidates. Most of them are one request the model
makes — `refine_task`, `summarize_note`, `suggest_tags` — and the tool is
the right shape for those. A few are chains: `decompose_and_create` asks a
model for a plan and then proposes every sub-task of that plan in one
proposal, and it carries a conditional — no plan means nothing to propose, and
a priority the app cannot read means the plan is refused.

## Idea

1. Pick the operation by its shape, and write down the evidence for the pick.
2. Keep the app's vocabulary at the boundary: the request in, the outcome out,
   both app types, no type of the runtime's shape among them.
3. Keep the write safety the whole surface rests on: a graph proposes, and
   nothing a graph can reach applies a proposal (#3896).
4. Keep what the user sees. The tool says the same things it said before.

## Decision

**The decomposition of a task — `decompose_and_create` — runs as a graph.**

### Why this operation, and not another

| Candidate | What it is | Why it is / is not the graph's shape |
|---|---|---|
| `refine_task`, `summarize_note`, `suggest_tags` | one request the model makes | a single step: no order, no branch. A graph would be a chain of one |
| `write_task_proposal`, `update_task` | a read, a decision, a write | one step with a condition inside it; the condition is a value, not a route |
| `decompose_and_create` | ask the model for a plan, then propose every sub-task of it | **two ordered steps and a decision between them**: the second step depends on what the first one found |
| the chat loop itself | one turn, one agent | not an operation the user names; it is the surface the operations are reached through |
| the proposal-first intake of #4124 | a natural-language request turned into a typed proposal | **not yet in the repository**: the scenario is an issue, not a flow, so there is no code to read the shape from |

The decomposition is also the only operation of that shape whose body is a
chain *and* a conditional today: the tool's own body carried "ask the model",
"read the answer", "read the priority", "propose each sub-task", "say nothing
when there is no plan". Moving that body into a graph is a move, not a
rewrite.

The intake scenario of #4124 was weighed against this pick and did not take
it. The rule #3903 set is the evidence of the repository, and the repository
has no intake flow yet -- the issue names one, and a named scenario is not a
shape a graph can be chosen by. What #4124 does say settles it anyway: it is
to reuse the existing decomposition and proposal use cases where they exist,
and its own acceptance criteria ask that a graph be kept only where it adds
material value over one tool or use case. The decomposition of a task is that
operation today, and #4124 is the scenario that will want a graph of this
shape once it exists -- a chain with a decision in it, and the same proposal
lifecycle underneath. The port this decision names is where that scenario
will land.

### The shape

```
Start -> plan -> decide --("found")--> propose --> report
                  \--("empty")--> nothing_to_propose -> report
```

- **plan** asks the model for the plan and reads the answer. It is the only
  node that reaches the network, and the only node that may be tried again
  (ADR `2026-12-28-a-node-of-a-workflow-is-bounded-and-only-safe-nodes-are-tried-again.md`).
- **decide** routes on what the plan found: sub-tasks, or none.
- **propose** puts every sub-task of the plan into one proposal. It is never
  tried again: a second attempt would leave the user two proposals of the same
  change.
- **nothing_to_propose** is the other branch's own node — whichever branch
  runs has to hand the terminal node the same type.
- **report** is the terminal node, and it answers in the app's own vocabulary.

### The boundary

| Where | What |
|---|---|
| `feature/ai/decomposition/TaskDecompositionWorkflow.kt` (commonMain) | the app's own port: `TaskDecompositionRequest` in, `TaskDecompositionOutcome` out |
| `core/adk/graph/AdkTaskDecompositionWorkflow.kt` (jvmAndroidMain) | the graph, the runtime's types, and the run |
| `feature/ai/tools/DecomposeAndCreateTool.kt` (commonMain) | the edge the model reaches: it asks the operation to run and reports what it produced |

The port is in commonMain and the graph is in jvmAndroidMain, because ADK is
not on commonMain (ADR `2026-12-23-typed-adk-graph-workflows.md`). The
operation is therefore *composed* where the runtime is, and *named* where the
app is: nothing of the runtime's shape is in commonMain, and the tool does not
know that a graph exists.

### The write safety

The graph reaches three ports: the model, the proposal repository, and the
current user. The port that *applies* a proposal is not among them, so the
graph cannot apply anything — the same rule the chat agent obeys (#3896).
What the user gets is a proposal, exactly as before.

### What the user sees, unchanged

| | Before | After |
|---|---|---|
| the plan | `planSource` is `llm` or `empty` | the same two words |
| the cap | twenty sub-tasks, the rest dropped and reported | the same |
| no plan | "The plan was empty, so there is nothing to propose." | the same |
| the model is down | an empty plan, and the caller falls back | the same |
| a priority that does not read | the reason, and nothing proposed | the same |
| the tasks | created only when the user confirms the proposal | the same |
| the run fails after the proposal was stored | the case did not exist: the store was the last step | the proposal, as if the run had finished |
| the run is cancelled | nothing at all | nothing at all, and the proposal that was stored stays |

### The evidence

The graph is driven by tests that assert on the user's data and not on the
operation's own report of what it did: the plan is proposed and nothing is
created; confirming the proposal creates the planned tasks and turning it down
creates nothing; the branch that found nothing proposes nothing; a model that
cannot be reached proposes nothing; a transient failure is tried again and a
permanent one is not; a node that runs too long is stopped; a cancelled run is
neither retried nor answered; and the proposal is offered once, whatever the
model did before it.

The result of a run is checked where it is fixed, and not only at the end of
it: a run that fails after the proposal was created answers with the proposal
and does not lose it, a run that is cancelled before the proposal was stored
leaves none, and a run that is cancelled after it keeps the one it had. A store
that fails to answer after it wrote the proposal is asked what it holds, and
the proposal it holds is not lost.

The chat path is untouched: the decomposition is reached through a tool, the
tool is in the catalogue as it was, and the tool's constructor takes the
operation's port rather than the model and the repository.

## Rationale

The decomposition was picked because it is the operation whose shape the graph
describes, not because the graph was looking for a home. A graph of a single
step would be a graph that draws a line and calls it a workflow; the
decomposition has two steps that must run in that order and a decision that
chooses between two continuations.

The tool stayed the model's way in. The model knows `decompose_and_create` and
its arguments, and it will keep knowing them: the tool's name, its description
and its input did not change. What changed is that the tool no longer *is* the
operation — it asks the operation to run. That is the seam the whole shape
depends on: the tool is in commonMain, the graph is not, and the two meet at a
port the app owns.

The failure semantics were kept as they were, including the one that looks
wrong at first: a model that cannot be reached is answered with an empty plan
rather than with an error. That is what the tool has always answered, and the
caller — the chat agent — falls back to a plan of its own on it. Changing it
would have changed what the assistant does when the endpoint is down, and that
is not what this issue is about. The one thing that did change is that a
cancellation is no longer answered with an empty plan: a stop is not a
failure to work around, and the run that was stopped answers nothing at all.

The graph made one more thing possible that the tool could not do, and it had
to be decided rather than left to chance. The tool's last step was the store,
so a proposal that was stored was the answer. The graph has a node after the
store, and a run can fail in it — and then the answer was lost: the run
reported no proposal while the user was holding one. So the result is recorded
at the point where the proposal is stored, and the run answers with it whatever
happens afterwards. The proposal is the point of no return: after it, the run
does not take it back, and it does not say that there is nothing to propose.
A stop is not a rollback either — a cancelled run leaves the proposal it had
already stored, and answers nothing at all.

The write of the proposal and the answer about it are two moments as well, and
the store may fail between them: the proposal is in the store and the write
says it failed. So the id of the proposal is named before the write, and a store
that failed to answer is asked what it holds — a proposal that is there is not
reported as missing, and a proposal that is not there is not reported as
stored. The read-back is the store's own, and the run's memory of what it wrote
stays what it is: the memory of one run, and not a persistent idempotency
record.

## Consequences

- The first compound operation of the app runs as a graph, and the shape of
  the graph is in the code rather than in the body of a tool. A second
  compound operation of the same shape follows the same three files.
- The tool is thinner, and the operation is testable on its own: the graph's
  tests do not go through the tool, and the tool's own contract — what it
  reports to the model — is one test away from the operation.
- The graph's behaviour is the app's, not the runtime's: the plan is read the
  way the tool always read it, the cap is the tool's cap, and the wording of
  every answer the model sees is the wording it saw before.
- A compound operation that is *not* a chain with a decision in it stays a
  tool. The graph is not the app's new default, and this decision does not
  make it one.
- The portable declarative workflow runtime (#4094–#4097) is a separate epic
  and is not started here: this graph is built on the runtime the app already
  has.

## Links

- #3903 — the issue this ADR answers
- #4123, #4124 — the user-facing scenarios; the intake of #4124 was weighed
  against this pick and did not take it
- #3895 — the spike that proved the shape
- #3896 — the write safety a graph's ports obey
- #3897 — the policy of a node: timeouts, retries and the budget of a run
- #3900 — the assembly the graph's run comes through
- `docs/decisions/2026-12-23-typed-adk-graph-workflows.md`
- `docs/decisions/2026-12-28-a-node-of-a-workflow-is-bounded-and-only-safe-nodes-are-tried-again.md`
- `docs/decisions/2026-12-28-the-run-of-a-turn-and-the-run-of-a-graph-are-assembled-once.md`
- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/graph/AdkTaskDecompositionWorkflow.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/decomposition/TaskDecompositionWorkflow.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/adk/graph/AdkTaskDecompositionWorkflowTest.kt`
