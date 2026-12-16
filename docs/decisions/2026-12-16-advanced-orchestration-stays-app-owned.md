---
title: 'Advanced orchestration is app-owned by contract; the JVM Desktop framework choice is deferred'
date: 2026-12-16
updated: 2026-12-17
status: deferred
status-was: accepted  # revised after the review of PR #3685
tags: ['ai', 'architecture', 'desktop']
issue: '#3571'
---

# Advanced orchestration is app-owned by contract; the JVM Desktop framework choice is deferred

## Context

Issue #3571 asked whether Spring AI Agent 0.8.0 - an incubating line published under a separate
group id, planned to be merged into Spring AI 3.0 in May 2027 - is a better foundation for
advanced JVM-only workflows than the orchestration the application already owns. The issue
allowed "no" as an answer and asked for a runnable prototype rather than an opinion.

The spike ran as a JVM-only module, :desktop-ai, with the application's own canonical tools
(ListAdrsTool, CreateTagTool), the application's own catalogue (McpToolCatalog), the
application's own schema translation (KoogJsonSchemaBuilder) and the application's own kill
switch (filterTools). It measured startup, memory and dependency size, and it exercised
cancellation, failure, interrupt/resume and shutdown. The findings are in
docs/research/3571-spring-ai-agent-evaluation.md.

What the spike established, and what it did not:

- Spring AI Agent can be wired into a separate JVM-only module, against the application's own
  tools; the catalogue and the app-owned write checks adapt to Spring's `ToolCallback`.
- The current proposal/approval workflow survives the framework's interrupt/resume, and
  cancellation, shutdown and interrupt behaviour are partly verified by offline tests.
- For the simple tool loop the spike ran, no substantial advantage over the application's own
  orchestration was demonstrated.
- Spring's native confirmation API is not reachable through the ordinary `ChatClient` API in the
  variant that was explored. That is a limitation of the platform, not an automatic blocker: the
  application can keep using its own approval workflow.
- The agent line is incubating and its API is moving. That is a maturity and maintenance risk,
  not a demonstration that it is architecturally unsuited.
- The spike did **not** exercise the advanced cases: branching over several outcomes, several
  specialised agents, nested workflows, a durable checkpoint store beyond the in-memory one, or
  per-profile credentials.

That last point is what the first version of this decision got wrong. It read "no advantage for
the tool loop that was measured" as "no advantage for advanced orchestration", and it read the
absence of a demonstrated benefit as a demonstrated absence of benefit. The measured scenario was
not representative of the scenario the question is about, so the general conclusion did not rest
on the evidence.

The first version also mixed two different questions. Whether the application's rules stay
app-owned is a boundary question, and it is settled independently of any framework. Whether a
framework should provide the orchestration engine on a given platform is a separate question that
the spike answered only for the case it happened to exercise.

One more assumption did not survive the review: that the same orchestration implementation must
serve every platform. Kotlin Multiplatform does not require it. Android could use Google ADK, the
JVM desktop could use Spring AI, and :shared would own the application and domain contracts that
both speak to. Different frameworks on different platforms are not, by themselves, an
architectural problem.

## Idea

- Keep the accepted no-go: Spring AI Agent is not adopted to replace the application's own tool
  call loop, which already does that job.
- Replace the general no-go with a deferred decision: the tool loop is settled, and the advanced
  orchestration question is open until a workflow that genuinely needs advanced orchestration
  exists and can be evaluated against it.
- Adopt Spring AI Agent for the desktop now, on the strength of the framework's existence and the
  shape of its API.

## Decision

- Spring AI Agent is **not** adopted to replace the application's simple tool execution. The
  spike showed no substantial advantage there, and the application's own loop already carries the
  tool call cycle.
- The question "should Spring AI Agent provide the JVM Desktop advanced orchestration engine" is
  **deferred**, not answered negatively. It is answered when a concrete JVM Desktop workflow that
  genuinely requires advanced orchestration exists - branching over several outcomes, several
  specialised agents, or nested workflows - and the question asked there is whether Spring AI
  Agent gives a substantial simplification over app-owned orchestration while the boundaries below
  are kept.
- Platform-specific agent framework adapters are an acceptable architectural direction: Google ADK
  for Android, Spring AI for the JVM desktop. :shared keeps the application and domain contracts
  that do not depend on a framework; neither Spring nor ADK moves into a shared source set.
- The following stay application-owned, whatever the framework:
  - the canonical tool catalogue and its JSON schemas;
  - the read/write classification of the operations;
  - the permission check and the write permit, enforced immediately before the write happens;
  - the profiles, the provider choice and the credentials;
  - the proposal/approval workflow and its user interface;
  - the persistence of the state and of the user's decisions;
  - the application-level interaction and event protocol;
  - cancellation and the lifecycle integration with the application.
- A framework is the implementation of the orchestration engine. It does not become the owner of
  the domain rules, of the permissions, of the user's decisions or of the persistence. A Desktop
  adapter implements the common application contracts; an ADK adapter for Android would do the
  same on its side.
- :desktop-ai stays a spike module, and the framework stays behind an adapter: no Spring artifact
  reaches :shared or the mobile runtime, so no production feature can be enabled by the spike by
  accident.
- The unreachable native confirmation channel is recorded as a limitation of the platform, not as
  a blocker; the application continues to use its own approval workflow until a framework can carry
  the decision itself.
- The incubating status and the API churn are recorded as maturity and maintenance risks to be
  managed by keeping the framework behind an adapter, not as proof of architectural unsuitability.

## Rationale

The previous conclusion was too categorical, and the reason was a category error: a result about
one measured scenario was used to answer a question about a different scenario. The spike
demonstrated no advantage for a simple tool loop. It demonstrated nothing at all about branching,
several specialised agents or nested workflows, so it cannot carry a verdict there.

The write-safety argument stays, with its scope corrected. The application's permit is checked
where the write happens, and that is worth keeping whatever the engine is. What the unreachable
confirmation channel shows is that the framework cannot be *given* the application's approval
policy - so the app's own approval workflow continues, and the framework is an engine that runs
behind an already-approved decision. It is not a reason to refuse the engine for the rest of the
application's work.

The API risk stays too, also with its scope corrected. An incubating line under its own group id,
a stable line that already deprecates its own tool-call entry point, and a planned merge into
Spring AI 3.0 - these argue for keeping the framework behind an adapter and for re-running the
spike against a stable release. They are arguments about maintenance cost, not about whether the
framework fits the architecture.

The size of the application and of the packaged distribution are not criteria of this decision and
no longer appear in its rationale. The measured classpath growth was never decisive on its own,
and a decision that rests on it would rest on the wrong ground.

What is decided here is the boundary, and it is decided because it is right for the application
regardless of the framework: the catalogue, the classification, the permit, the profiles, the
approval workflow, the persistence, the interaction protocol and the lifecycle belong to the
application, because they are the application's rules and the user's decisions. A framework that
takes them over would be a framework the application no longer owns.

Leaving the framework question open is cheap and honest. Nothing changes in production; the
spike module keeps its isolation check and its footprint measurement, and they can be pointed at
any Spring AI release. The alternative - keeping the general no-go - would have closed a question
the evidence did not answer, and would have done so with a rationale that does not survive review.

## Consequences

- No Spring dependency enters the application today, and the mobile runtime stays untouched by
  construction rather than by a promise.
- The application-owned list in the Decision is now an explicit contract that any future adapter
  has to satisfy. It is the checklist the deferred question is answered against.
- Two AI stacks are permitted - ADK on Android, Spring AI on the desktop - and the cost of that is
  accepted: two tool-adaptation layers and two sets of bugs, offset by the shared layer holding
  contracts rather than the engine.
- A workflow that needs a durable interrupt still models it as a proposal, not as a framework
  checkpoint, unless the framework's checkpoint store is the one that survives the pause. The
  application's own persistence stays the only store.
- The spike module stays in the tree as the harness for the next version of Spring: the isolation
  check and the footprint measurement are tasks that can be pointed at any Spring AI release.
- The question is not closed forever, and it is not closed by silence either: the condition for
  reopening it is written down, and the evaluation report states the same condition for the tool
  loop that this decision settles.

## Links

- docs/research/3571-spring-ai-agent-evaluation.md - the measurements and the findings the
  decision rests on, and the verdict for the tool loop.
- desktop-ai/src/main/kotlin/com/singularity/todo/desktopai/SpringToolBridge.kt -
  the adaptation, and the permit that is checked inside the callback.
- desktop-ai/src/main/kotlin/com/singularity/todo/desktopai/SpikeAgent.kt - the
  graph the spike ran.
- desktop-ai/build.gradle.kts - the isolation check and the footprint task.
- docs/decisions/2026-12-16-spike-scope-close-waits-for-its-threads.md - the shutdown contract of
  the spike's scope.
- docs/decisions/2026-12-17-the-approval-payload-carries-the-whole-plan.md - the approval payload
  carries the whole plan.
- Issue #3571 - the spike and its acceptance criteria.
- PR #3685 - the spike branch, whose review prompted this revision.
