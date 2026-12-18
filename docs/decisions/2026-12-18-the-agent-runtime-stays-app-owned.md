---
title: "The agent runtime stays app-owned: ADK Kotlin does not earn a place on the desktop"
date: 2026-12-18
status: accepted
tags: [ai, dependency, agent, desktop, spike]
---

## Context

The application owns its AI contracts since #3678: `TextGenPort`, `AgentEvent`, `AppTool`/`JsonTool`,
`McpToolCatalog`, the provider configuration, and a tool loop (`ToolCallLoop`) that runs the same code on
Android and on the JVM desktop. The parent epic #3773 asked whether Google ADK for Kotlin could become the
**shared** runtime for both platforms; the child spike #3774 was to answer that on the desktop, where the
Spring AI spike (#3685) had left the question open.

The spike ran ADK Kotlin Core 2.1.0 in the desktop's own JVM test environment and drove the application's own
`AppTool` definitions through ADK's tool API. Behaviourally it passed: streaming, cancellation during the
model and during a tool, tool failures, malformed arguments, per-call model resolution and the write policy
all behaved the way the application's contracts ask for. The report is
`docs/research/3774-adk-jvm-desktop-spike.md`.

Two facts decided it.

- **ADK's only bundled model integration is Google's.** The application's providers are OpenAI,
  OpenAI-compatible, Anthropic-compatible, Ollama and a custom base URL. To use them, the spike had to write
  the integration the application already has — the application's `CompletionPort` presented to ADK as a
  `Model`. With that in place ADK contributes orchestration and nothing else, and the orchestration is a
  loop the application already owns in `commonMain` for both platforms.
- **The cost is the distribution.** ADK adds 110 artifacts and 71.2 MiB (+36 %) to the shipped desktop
  classpath, most of it a Google Cloud / gRPC stack; it holds ~6.2 MiB of heap and ~400 classes after a
  turn, and adds ~43 ms to the first turn. It also brings a session model that would sit beside Room's
  transcript, proposal and usage stores.

## Idea

The question "would a framework do this better?" is worth asking once per candidate, with the same
measurements and against the same contracts — which is what #3685 did for Spring AI and what #3774 did for
ADK. The answer both times was the same, for different reasons: the application's own runtime already owns
the behaviour, and the framework's value is only reachable through an adapter that gives the framework back
the application's own contracts.

A third spike is only worth running when the candidate changes what the adapter would have to do.

## Decision

**ADK Kotlin does not become the agent runtime — on the desktop and, by the same argument, on Android.** The
orchestration stays app-owned, and the ADK spike stays in the tree as a **test-only** measurement.

Concretely:

- `com.google.adk:google-adk-kotlin-core:2.1.0` is a **test-only** dependency of the desktop module. The
  shipped runtime classpath must resolve zero `com.google.adk` entries; the dependency is declared in the
  top-level `dependencies {}` block and not in the module's `sourceSets { test { … } }` block, whose handler is
  the project's own and would leak an `implementation` onto the shipped runtime.
- No production contract changes: `TextGenPort`, `AgentEvent`, `AppTool`, `JsonTool`, `McpToolCatalog`,
  `ToolCallLoop` and `AiAgentService` are untouched, and the spike adds no second tool catalogue, no second
  schema source and no second persistence store.
- The spike is re-run when **one** of two things changes: ADK ships a non-Google model integration (or a
  documented way to point one at a custom base URL), or a caller needs a runtime feature the application's
  loop does not have — multi-agent delegation, a planner, a vector store, a resumable multi-session run.
- A **custom `Model`** is the only part of ADK worth keeping in mind: it is the seam at which the
  application's own transport could be handed to any framework. The spike's `AdkModelBridge` is the worked
  example, and it is the reason the verdict is about the framework rather than about the transport.

## Rationale

The decision rule of #3774 was: recommend ADK only if the desktop spike passes the behavioural and
configuration checks **and** its dependency and packaging cost is acceptable. The behaviour passed; the cost
and the provider coverage did not.

The framework was not rejected for being Android-only, for an API mismatch, or for a cancellation problem —
none of those was the blocker. It was rejected because the only thing it would add is an orchestration layer,
and the application already has that layer, in the same code for both platforms, with the application's own
providers, persistence and write policy already behind it. Paying 71 MiB and a Google Cloud stack for that is
a bad trade, and the trade does not improve on Android: the same reasoning applies there, and the Android
variant of ADK was not even resolved in this spike.

The Spring AI spike reached the same verdict through a different door (#3685): its confirmation channel was
unreachable, so adopting it would have *added* a write-safety surface. ADK's door is the provider list. Two
candidates, two different blockers, one answer — and, more usefully, one rule for the next candidate: the
value of a framework here is the part of it that the application cannot write itself, and ADK's is empty.

## Consequences

- The shipped desktop distribution keeps its current size and its current runtime cost; nothing in the
  application's behaviour changes as a result of this spike.
- The desktop module carries a test-only dependency on a framework that is not used. That is the price of
  keeping the measurement reproducible: the spike is the thing to re-run when ADK's provider set grows, and
  a measurement that is not in the tree is a measurement that has to be redone from scratch.
- ADK's API facts are recorded where they can be found again: the schema crosses whole in 2.1.0 (the lossiness
  of the 0.2.0 line is gone), there is no plan event, no model catalogue, `Model.connect()` throws, partial
  events are not stored (so the closing event repeats the whole text of a streamed turn), and the runner owns
  no threads or timers.
- If a future candidate *does* earn its place, the shape of the adoption is already decided: the tool
  catalogue, the write policy and the transport stay the application's, and the framework sits behind
  `TextGenPort`. The spike's bridges are the prototype of that shape.
- The parent epic #3773 stays open only for the Android-side question, which this spike did not answer.

## Links

- Report: `docs/research/3774-adk-jvm-desktop-spike.md`
- Spike: `desktopApp/src/jvmTest/kotlin/com/singularity/todo/spike/adk/`
- Dependency: `gradle/libs.versions.toml`, `desktopApp/build.gradle.kts`
- Issues: #3774 (this spike), #3773 (the epic), #3685 / #3571 (the Spring AI spike, and the verdict this
  comparison continues)
- Related: `shared/src/commonMain/kotlin/com/singularity/todo/core/ai/ToolCallLoop.kt`,
  `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/contract/`
