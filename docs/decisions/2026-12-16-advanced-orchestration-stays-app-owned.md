---
title: 'Advanced orchestration stays app-owned; Spring AI Agent is not adopted'
date: 2026-12-16
status: accepted
tags: ['ai', 'architecture', 'desktop']
issue: '#3571'
---

# Advanced orchestration stays app-owned; Spring AI Agent is not adopted

## Context

The application is KMP: the same AI code runs on Android and on the JVM desktop
application. The desktop process runs on JDK 21 and may afford JVM-only
dependencies; the mobile runtime may not, and :shared may not either.

Issue #3571 asked whether Spring AI Agent 0.8.0 - an incubating line published
under a separate group id, planned to be merged into Spring AI 3.0 in May 2027
- is a better foundation for advanced JVM-only workflows than the orchestration
the application already owns. The issue allowed "no" as an answer and asked for
a runnable prototype rather than an opinion.

The spike ran as a JVM-only module, :desktop-ai, with the application's own
canonical tools (ListAdrsTool, CreateTagTool), the application's own catalogue
(McpToolCatalog), the application's own schema translation
(KoogJsonSchemaBuilder) and the application's own kill switch (filterTools). It
measured startup, memory and dependency size, and it exercised cancellation,
failure, interrupt/resume and shutdown. The findings are in
docs/research/3571-spring-ai-agent-evaluation.md.

Three of them decide the question:

- A tool that Spring is told needs a confirmation is never executed by
  ChatClient: the call returns empty content, no error and no write. The
  release channel that would let an application decide (ToolCallConfirmationPolicy,
  ToolCallDecisions) is reachable only through a hand-built
  DefaultToolCallingManager / ToolCallingAdvisor, not through ChatClient.create(model).
- The stable line already deprecates its own tool API: every
  ChatClientRequestSpec.toolCallbacks(...) overload is @Deprecated in Spring AI 2.1,
  in favour of tools(Object...).
- The graph's durable resume needs a CheckpointStore, and the application's own
  proposal pipeline already persists the thing that has to survive a pause.

## Idea

Keep the orchestration app-owned, and let the spike module be the place where
the question is re-asked against the next version of Spring.

## Decision

- Spring AI Agent is not adopted. The advanced orchestration stays in the
  application's own code, on the application's own tool loop, with the
  application's own proposal pipeline as the durable form of a human decision.
- :desktop-ai stays a spike module. Nothing in the application depends on it,
  so no production feature can be enabled by it by accident, and no Spring
  artifact can reach :shared or the mobile runtime.
- The application's write-safety policy stays where it is: the catalogue's
  WriteBehavior, the proposal pipeline and the permit that is checked where the
  write happens. No framework gets to decide that a write may happen.
- The spike is re-run against Spring AI 3.0 when it ships, with the same module
  and the same questions. The question that would change this decision is
  whether the confirmation channel became reachable from the stable API.

## Rationale

The alternative - adopting the agent line for the desktop-only workflows - was
rejected on the evidence, not on taste. The two capabilities the graph was
supposed to add are already present in the application's own shapes: a write
that needs a human is a proposal, which Room persists and the UI renders, and
the application already owns the event stream of the built-in chat.

Adoption would also have added a write-safety surface rather than removed one.
Because Spring's confirmation channel is unreachable from the stable API, the
application's permit would still have to be enforced - inside a second
framework's callback, against a second set of type names. A second surface for
the same rule is a second place for it to be wrong.

The API risk is the third reason. 0.8.0 lives under its own group id, the
stable line that ships beside it already deprecates its own tool-call entry
point, and the whole line is planned to be dissolved into Spring AI 3.0. Code
written against it now would be code written against an API whose home is
moving, for a benefit that was not demonstrated.

The cost was real but not decisive: 17 MiB added to a 226 MiB desktop
classpath, 9 MiB of it Spring's own. On its own that would not have decided
the question.

## Consequences

- No Spring dependency enters the application. The desktop classpath does not
  grow by 17 MiB, and the mobile runtime is untouched by construction rather
  than by a promise.
- A workflow that needs a durable interrupt models it as a proposal, not as a
  framework checkpoint. The application's own persistence stays the only store.
- The spike module stays in the tree as the harness for the next version: the
  isolation check and the footprint measurement are tasks that can be pointed
  at any Spring AI release.
- The question is not closed forever. It is closed for 0.8.0, with the
  conditions for reopening it written down.

## Links

- docs/research/3571-spring-ai-agent-evaluation.md - the measurements and the
  findings the decision rests on.
- desktop-ai/src/main/kotlin/com/singularity/todo/desktopai/SpringToolBridge.kt -
  the adaptation, and the permit that is checked inside the callback.
- desktop-ai/src/main/kotlin/com/singularity/todo/desktopai/SpikeAgent.kt - the
  graph the spike ran.
- desktop-ai/build.gradle.kts - the isolation check and the footprint task.
- Issue #3571 - the spike and its acceptance criteria.
