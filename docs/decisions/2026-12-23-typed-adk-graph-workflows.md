---
title: 'A typed ADK graph is the shape a compound operation takes'
date: 2026-12-23
status: accepted
tags: [ai, adk, kmp, workflow, build]
issue: '#3895'
---

# A typed ADK graph is the shape a compound operation takes

## Context

The agent runtime is Google ADK, and every turn runs through one `LlmAgent`
(ADR `2026-12-18-the-agent-runtime-is-google-adk.md`). ADK also publishes a
*workflow* API: a graph of typed nodes, joined by edges and selected by routes.
Nothing in the app used it — the runtime built one agent per turn, and the graph
APIs were a capability nobody had touched.

A compound operation is not that. "Read a note, find the actions in it, propose
them as tasks" is three steps in a fixed order, and the second step depends on
what the first one found: a note without actions has nothing to propose, and a
note with actions has exactly one proposal to make. Written as one `AppTool`,
that tool carries a chain of steps and a conditional in its body; written as
ordinary code, it carries them as functions and an `if`.

The question #3895 asked was whether ADK's graph API is mature and compatible
enough to own that shape for real — and, if it is, where the boundary between
the app and the graph is drawn.

## Idea

1. Keep every operation in one `AppTool`, and let the tool's body be the chain.
2. Let ADK own the graph: the nodes, the edges, the routes, the run lifecycle
   and the cancellation, and let the app own the nodes' bodies and the ports
   those bodies call.
3. Adopt the graph API only if it earns its keep: the smallest useful shape, no
   generic workflow framework of the app's own, and no ADK type on the other
   side of the app's ports.

## Decision

**GO — with a narrow boundary and one build-level change.**

### The evidence

| Question | Answer | Where it is shown |
|---|---|---|
| Exact version | `google-adk = "2.2.0"` | `gradle/libs.versions.toml:64` |
| Artifacts | `com.google.adk:google-adk-kotlin-core`, `com.google.adk:google-adk-kotlin-integrations-openai` | `gradle/libs.versions.toml:339-340` |
| Where they are used | `jvmAndroidMain` — both Android and JVM get them | `shared/build.gradle.kts:543,547` |
| Android/JVM support | Maven Central publishes `android` and `jvm` variants (plus a common metadata variant) for both artifacts | the published POMs |
| Experimental status | The workflow API (`com.google.adk.kt.workflow`) is **not** experimental in 2.2.0. The experimental opt-ins in this artifact are elsewhere (`NodeTool`, the auth pieces) — none of them on the path a graph takes | the artifact's annotations |
| Public API used | `workflow(name) { }`, `Start then node`, `node.then(node)`, `node.route { tag then t; otherwise(t) }`, `node<I, O>(name) { context, input -> … }`, `context.routes = listOf(Route.Tag("x"))`, `App(appName, rootNode)`, `InMemoryRunner(app)`, `runner.runAsync(userId, sessionId, newMessage = Content.fromText(Role.USER, text))` | `AdkGraphPrototype.kt` |

Two behaviours of the runtime shaped the prototype and are worth writing down,
because they are what the tests assert:

- a node that throws **re-throws** into the run, with the original exception as
  the cause — a failed node fails the graph, it does not silently continue;
- node bodies run on `Dispatchers.IO`, and a cancelled run propagates the
  cancellation into the node — so a node's own cancellation checks have to be
  cooperative, and the tests prove the cancellation reaches the node body.

### The one build-level change the graph needs

The workflow DSL does not compile into an Android target at bytecode level 11.

ADK's artifacts are class-file version 61 — Java 17 bytecode — and the only
public way to create a typed node is `node()`, which is an `inline` function:
Kotlin has to copy the callee's bytecode into the caller's class file, and it
refuses to inline bytecode built for a higher target than the one it is writing.
The compiler says so exactly:

```
e: Cannot inline bytecode built with JVM target 17 into bytecode that is being built with JVM target 11.
```

There is no way around it from the outside. ADK's `buildFunctionNode` — the
function `node()` inlines — is `internal`, `FunctionNode`'s constructor is
`private`, and the builder's codec setters are `internal`: the public surface
offers the inline DSL and nothing else. A graph therefore exists on Android only
at a bytecode level of 17 or more.

So the Android targets move to 17: `:shared`'s android target, `:androidApp`
and `:pro` — every module that carries the app's own Android code. The JVM
targets are already above that (the toolchain is 21).
Nothing about the app's behaviour changes: the Android device runs DEX, D8
already desugars the JVM-17-bytecode ADK dependency the app ships today, and
no Java-17 *language* feature is used. What changes is the level of the app's
own classes, and the level has to be uniform across the modules that call each
other.

### The smallest useful graph shape

Sequential chain plus one conditional branch plus a terminal node. A parallel
fan-out and a join node earn nothing yet: the candidate operation has one
branch and one terminal, and a second branch would be speculative. The shape
that was prototyped:

```
Start -> extract -> decide --("found")--> propose  --> report
                   \--("empty")--> nothing_to_propose -> report
```

A route selects one branch: the edge whose route the node emits fires, and the
branch it does not select does not run. The empty branch still needs a node of
its own, because whichever branch runs has to hand the terminal node the same
type.

### The migration boundary

- The graph is built and run in
  `shared/src/jvmAndroidMain/.../core/adk/graph/`. It is in the same source set
  as the ADK runtime itself, and no ADK type appears in
  `:shared/commonMain` or in an application-facing port.
- The app owns the request and the result: `GraphRequest` in, `GraphOutcome`
  out, both app types and both serializable. A node's edges are typed, but the
  types that cross the boundary are the app's.
- A node's body calls the app's own ports and use cases — `GraphActionSource`
  (read-only) and `GraphProposalSink` (propose-only). The port that *applies* a
  proposal is not in reach of a graph: a graph can propose, and a graph cannot
  write to the user's data (#3896).
- The run's activity is mapped into the app's existing `AgentEvent` vocabulary
  — a node that finishes is a step of the plan, the result is text, the end of
  the run is the end of the turn. Nothing about the graph's shape (its nodes,
  its edges, its routes) reaches the reader.
- No `requestInput`, no durable checkpoints, no production write nodes, and no
  multi-agent delegation. The prototype is a prototype: nothing in the app
  calls it yet, and a production implementation is a separate issue.

### The candidate use case

*"Read a note, find the actions in it, propose them as tasks."* It is the one
compound operation in the app whose steps are genuinely ordered and whose
second step depends on the first one's result. Compared with the paths that
already exist:

| Path | What it is good for | Why the graph is not the answer there |
|---|---|---|
| One `AppTool` | a single request the model makes | the tool body would carry the chain and the conditional itself |
| A use case | a domain operation | a use case is a function; it has no route to select and no plan to report |
| A typed ADK graph | an ordered chain with a decision in it | the shape that fits only when the order and the branch are the point |

So the graph is *not* simpler than a tool or a use case for every operation. It
is the right shape for this one, and only for operations of that shape.

## Rationale

The graph API is not experimental, it ships Android and JVM variants of the
artifacts the app already depends on, and it needs no second workflow library.
That removes the three reasons the spike could have ended in NO-GO.

What decides it is the boundary. A graph is a way of writing a chain of steps
in a shape that a runtime owns; if the app's own types stop at the graph's
edge, the graph is a detail of how a compound operation runs, and the app's
domain stays testable without it. If ADK's types leaked into the app's ports,
the graph would be the app's architecture instead of its implementation — and
that is the outcome this ADR refuses.

The narrow ports are the load-bearing part. `GraphProposalSink` proposes and
does not apply; there is no "apply" port for a node to reach. A graph that
proposes and a user who confirms is the same boundary the chat agent has
(#3896), so the compound operation does not get a second, weaker rule.

The bytecode level is the one price. It is a price worth paying only because
the alternative is that ADK's graphs do not exist on Android at all — and an
agent feature that works on the desktop and not on the phone is not a feature
of this app. The cost is one number in three build files.

## Consequences

- A production compound operation, when there is one, is built in
  `core/adk/graph/` behind app-owned request and result types, and its nodes
  call app ports and use cases. It does not become a framework of the app's
  own, and it does not get its own DSL.
- The Android bytecode level is 17. A future dependency that ships JVM-11
  bytecode still compiles into it; a future one that ships JVM-21 bytecode will
  not, and the same compiler error is what will say so.
- The prototype stayed a prototype until a production issue asked for it
  (#3903, ADR `2026-12-28-the-decomposition-of-a-task-runs-as-a-graph.md`).
  The production graph is the decomposition of a task, and the prototype now
  lives in the test sources -- as the evidence the verdict was based on, not as
  a runtime the app ships and calls nobody. It is covered by tests that pin the
  ordering, the branch selection, the failure propagation and the cancellation,
  so the shape is known to work when someone needs it.
- The graph is not the answer for a single-step operation, and the ADR does not
  make it one. If a second compound operation arrives whose shape does not fit
  "sequential chain, one branch, one terminal", the graph is re-decided then.
- Parallel fan-out, `requestInput` and durable checkpoints stay out. Nothing in
  the candidate operation needs them, and an unused capability in a decision is
  a cost.

## Links

- #3895 — the spike this ADR answers
- #3896 — the proposal/confirmation boundary a graph's ports obey
- `docs/decisions/2026-12-18-the-agent-runtime-is-google-adk.md`
- `docs/decisions/2026-12-18-the-tools-and-their-rights-are-adks.md`
- `docs/decisions/2026-12-18-the-conversation-memory-is-adks-session.md`
- `docs/decisions/2026-12-18-the-model-catalogue-and-the-retries-live-next-to-the-runtime.md`
- `docs/decisions/2026-10-14-jdk21-toolchain-koin-entry-hoist.md` — the toolchain
  decision that left the Android bytecode level at 11
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/adk/graph/AdkGraphPrototype.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/adk/graph/AdkGraphPrototypeTest.kt`
