---
title: 'The run of a chat turn and the run of a graph are assembled once'
date: 2026-12-28
status: accepted
tags: [ai, adk, kmp, architecture]
issue: '#3900'
---

# The run of a chat turn and the run of a graph are assembled once

## Context

The agent runtime is Google ADK, and a chat turn is one `LlmAgent` run
(ADR `2026-12-18-the-agent-runtime-is-google-adk.md`). The runtime also publishes a
workflow API: a graph of typed nodes (ADR
`2026-12-23-typed-adk-graph-workflows.md`). Both are *roots* of a run — the
thing the runner is given — and the run around them is the same shape in both
cases: a runner, a session the run belongs to, a message the run starts with,
and a flow of events.

That shape was written once, inside the chat adapter. When the first compound
operation became a graph, the graph needed the same shape, and the two copies
drifted the way two copies do: the graph's run had to invent its own way of
naming a session and its own way of seeding a conversation, and the chat's run
had grown a second way of doing what it already did.

Two copies of the run are not a style question. The session is where the
runtime keeps its memory, and a run that names its session differently from the
turn before it is a conversation the runtime does not remember — the failure
mode the session decision was written to prevent
(ADR `2026-12-18-the-conversation-memory-is-adks-session.md`).

The question #3900 asked was how the per-turn assembly could be isolated so
that the chat agent and the graph workflows share one boundary, without
changing what the chat does.

## Idea

1. Move the assembly of a run — the runner, the session, the invocation — out
   of the chat adapter into a class of its own, and let both roots come
   through it.
2. Move the assembly of the *agent* — the model, the tools, the kill switches,
   the bound on the rounds — out of the chat adapter too, so the adapter keeps
   only what the adapter alone knows: the provider, the profile, the
   transcript and the turn's own failure vocabulary.
3. Change nothing the user can see: the chat turn must behave exactly as it
   did before the extraction.

## Decision

**One assembly, two consumers, no behaviour change.**

### The seam

`core/adk/AdkRunAssembly.kt` owns the run:

| What it owns | Why it is here |
|---|---|
| the runner (`InMemoryRunner`) | one way to start a run, whatever the root is |
| the store of the conversations | one way of naming and of seeding the run's memory |
| the session id | a named conversation keeps its name; an unnamed run gets one of its own and forgets it |
| the invocation | the message and the run's own bound |

It has two entry points, one per kind of root:

- `runAgent(agent, request, plugins)` — the chat turn;
- `runGraph(root, request, plugins)` — a workflow graph.

Both take the app's own `AdkRunRequest`: whose the run is, the conversation it
belongs to (or none), what it is told, and the bound the root carries. No type of
ADK's shape crosses back out of it.

The store of the conversations is the app's, and only a run that belongs to a
conversation needs it. An assembly that was given none serves the runs that
belong to no conversation -- a graph's run -- and says so if it is asked to
remember one. The graph therefore does not depend on the chat's memory, and the
two roots do not drag each other's dependencies along.

### The agent

`core/adk/AdkChatAgent.kt` owns the agent of one turn: the tool catalogue with
its recording wrapper and its live kill switches, the model with the transport's
retries behind it, the bound on the rounds, and the log that says which tools
were switched off. It is built per turn, because what the turn may do belongs
to the turn and not to the agent.

The chat adapter (`AdkTextGen`) keeps what only it knows: the provider and the
profile behind it, the remote configuration, the transcript, and the turn's own
failure vocabulary.

### What did not change

- `AdkTextGen`'s constructor, its `TextGenPort` behaviour and the events the
  turn emits are the same. The round bound is still four rounds of tool calls
  and a closing call; it simply lives in `AdkChatAgent.MAX_ROUNDS` now.
- The chat run still restores its conversation from the app's transcript where
  the runtime's memory is empty, and an unnamed turn's memory still belongs to
  that turn alone.
- The chat run still carries the error plugin and the diagnostics that count
  the transport's retries.

## Rationale

The seam is worth having because it has two consumers. A helper with one caller
is a helper; a helper with two is a boundary, and a boundary is where a rule
can live. The rule that lives here is the one that was previously written twice
and could drift: *how a run is named, seeded and invoked*.

The extraction was done as an extraction, not as a rewrite. Every moved piece
kept its body; the diff is code moving out of a class that had grown two
responsibilities, and the behaviour-equivalence is carried by the chat tests
that already existed and by the graph tests that now run through the same
assembly.

The alternative — letting the graph build its own runner — was rejected for the
reason the session ADR gives: two ways of naming a session is two ways of
forgetting a conversation.

## Consequences

- The chat adapter is smaller, and the pieces it lost are testable on their own.
- A second compound operation does not write a runner: it builds a graph and
  hands it to `runGraph`.
- `AdkRunAssembly` is internal to `shared`, and it is the only place that
  knows how a run is started. A run that needs something else — a plugin, a
  different bound — takes it as an argument rather than by growing the
  assembly.
- The assembly is not a framework: it does not discover roots, it does not
  configure them, and it knows nothing about the app's domain. A second
  runtime, when there is one, is a second assembly.
- The assembly is open, and only so a test can stand where a run's events are
  carried and break them. A run can fail in ways the runtime alone cannot
  produce on demand, and a graph has to be seen failing halfway through its
  own run. A subclass in a test does not grow the assembly and is not a
  second runtime: it says the same thing about the run, and says it wrong on
  purpose.

## Links

- #3900 — the issue this ADR answers
- #3903 — the first compound operation that runs as a graph
- `docs/decisions/2026-12-23-typed-adk-graph-workflows.md`
- `docs/decisions/2026-12-18-the-conversation-memory-is-adks-session.md`
- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkRunAssembly.kt`
- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkChatAgent.kt`
- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkTextGen.kt`
