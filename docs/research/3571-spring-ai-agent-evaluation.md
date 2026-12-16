# 3571 — Evaluate Spring AI Agent for optional JVM-only advanced workflows

Status: spike recorded 2026-12-16 (branch `3571`).
Outcome: **no-go for the tool loop; the advanced-orchestration question is deferred.** The spike runs, measures and
answers every question the issue asked, but it demonstrates no advantage over the orchestration this application
already owns **for the simple tool loop it ran** — and it adds a second write-safety surface instead of removing one.
That verdict settles the tool loop only. The scenarios the advanced-orchestration question is about — branching over
several outcomes, several specialised agents, nested workflows — were not exercised, so that question stays open
instead of closed. The application's own rules stay app-owned whatever the engine turns out to be; the module stays a
spike, and no production feature is enabled by it. The decision is in
`docs/decisions/2026-12-16-advanced-orchestration-stays-app-owned.md`.

## Question

Is Spring AI Agent 0.8.0 — or stable Spring AI 2.1 `ChatClient` without the agent module — a better foundation for
advanced **JVM-only** workflows than the orchestration this application owns today? A valid answer is "no".

The boundaries the issue set: Spring must not enter `:shared`, `:androidApp` or the mobile runtime; no production
Spring Boot dependency; no writes without a human permit; the canonical tools and the catalogue stay the app's.

## What was built

A JVM-only Gradle module, `:desktop-ai` (`desktop-ai/src/main/kotlin/com/singularity/todo/desktopai/`), that:

| file | what it holds |
|---|---|
| `SpringToolBridge.kt` | the app's canonical Koog tools wearing Spring's `ToolCallback` interface |
| `SpikeAgent.kt` | the workflow as a Spring graph: `start → plan → (approve \| execute) → execute → end` |
| `ChatClientSpike.kt` | the same workflow on the **stable** Spring AI 2.1 `ChatClient` |
| `SpikeEnvironment.kt` | the app's own `ListAdrsTool` and `CreateTagTool`, plus the fakes the spike needs |
| `SpikeProtocol.kt` | the app-facing value types and the approval desk |
| `SpikeScope.kt`, `SpikeMeasurements.kt`, `Main.kt` | the scope, the measurement probes and the runnable demo |

Nothing in the spike owns a domain rule. The tool surface comes from the app's `McpToolCatalog`, the input schema
from the app's `KoogJsonSchemaBuilder`, the kill switch from the app's `filterTools`, and the write classification from
the catalogue's `WriteBehavior` — the same four owners the MCP server and the in-app agent read.

The module is **not referenced by any other module**, so no production feature can be switched on by it by accident.

### How to run it

```
./gw :desktop-ai:test                  # 29 offline tests, no key, no network
./gw :desktop-ai:run                   # the demo: a read-only turn and an approved write
./gw :desktop-ai:verifySpringIsolation # Spring must not be in the mobile/shared graphs
./gw :desktop-ai:springFootprint       # what Spring AI Agent adds to the desktop classpath
```

## Method

- **Offline.** The model is Spring's own `ScriptedChatModel`, so the spike runs without a provider key and without a
  network. That also makes the *behaviour* reproducible: the model asks for a tool by name, the app answers.
- **The app's tools, unchanged.** `ListAdrsTool` reads the repository's real decision records; `CreateTagTool` writes
  through the app's proposal repository (a fake, in memory — the spike needs to see that a proposal appeared, not to
  store one).
- **The permit is the app's.** A write is refused *inside the callback* unless the run carries a permit naming that
  tool. The permit is written from a human's answer and from nowhere else.

## The workflow

```
  start → plan ──(read-only calls)──→ execute → end
             └──(a write)──────────→ approve → execute → end
```

The branch is decided by the **application's** rule (`SpringToolBridge.needsPermit`, which reads the catalogue), not
by the model and not by a heuristic about the tool's name. The graph carries its state as JSON text, because a
checkpoint has to survive a restart and a framework type would have to be trusted to.

## Measurements

Desktop baseline and spike classpath, from `:desktop-ai:springFootprint` (the difference, not the totals, is the
answer — everything the two share is already paid for):

| | MiB |
|---|---|
| desktop application runtime classpath | 226 |
| spike runtime classpath | 210 |
| added by the spike | 17 |
| of which Spring's own artifacts | 9 |

The largest of the added artifacts: `spring-core` 2027 KiB, `jackson-3` databind 1913 KiB, `reactor-core` 1893 KiB,
`spring-context` 1376 KiB, `micrometer-core` 945 KiB, `spring-ai-model` 574 KiB, `spring-ai-agent` 241 KiB. The
`jtokkit` 3170 KiB that also shows up is Koog's, and the desktop app already carries it.

Runtime, from `:desktop-ai:run`:

| | |
|---|---|
| first run (agent build + model call + tool call), cold | 1828 ms |
| first run, warm (classes already in the page cache) | 440–490 ms |
| steady state after the demo | uptime ~1.0 s, heap 24 MiB, classpath 210 MiB |

The 1.8 s is the honest number for "a graph-based agent with a tool call, cold"; every run after the first costs
about half a second. The 24 MiB is the honest number for "the heap such a run holds", and it is small next to the
226 MiB the desktop application already loads. (The demo prints 6 MiB for "Spring's own" because it counts the jars
whose name starts with `spring`; the 9 MiB above is the wider set — Spring plus Micrometer, Reactor and Jackson —
that Spring AI drags in under other names.)

## Comparison

| | Spring AI 2.1 `ChatClient` | Spring AI Agent 0.8.0 (graph) | App-owned orchestration (today) |
|---|---|---|---|
| maturity | stable | incubating, separate group id `org.springframework.experimental.ai` | owned, tested, shipped |
| tool call loop | built in | built in (`executeToolCalls`) | app-owned (`ToolCallLoop`) |
| human-in-the-loop | app writes the loop | `interrupt` node + `InteractionRequiredException` + checkpoint | app-owned (proposal pipeline) |
| durable resume | n/a | `CheckpointStore` (the spike used the in-memory one) | Room (the proposal pipeline) |
| write permit | app-owned | app-owned (Spring's own confirmation channel is unreachable — below) | app-owned |
| event stream | `ChatModelFrame` / streaming | `AgentEvent` (tool started/failed, run interrupted/completed, model frames) | app-owned |
| per-request credentials | possible, not measured | possible, not measured | app-owned per profile |
| cost | Spring AI 2.1 + Spring Framework 7.1 | the above + agent/checkpoint | already paid |
| JVM-only | yes | yes | no — the same code runs on Android |

## Findings

### 1. Spring's own confirmation channel is not reachable through `ChatClient`

This is the finding that decides the write-safety question.

A tool whose metadata says it needs a confirmation (`ToolMetadata.requiresConfirmation(true)`) is **never executed**
by `ChatClient`: the call comes back with empty content, no error and no write — the model simply gets nothing back.
Spring's native release channel for that (`ToolCallConfirmationPolicy`, `ToolCallDecisions`) is reachable only through
a hand-built `DefaultToolCallingManager` / `ToolCallingAdvisor`, not through `ChatClient.create(model)`.

Consequence: adopting the graph would **not** let the app hand its write-safety policy to Spring. The bridge therefore
reports `requiresConfirmation = false` and enforces the app's permit **inside the callback**, where the write would
happen — an unapproved write throws `WriteNotApprovedException` and nothing is written. The spike records what the
platform does with the flag in a test of its own (`Spring is not told to ask for its own confirmation by default`).

### 2. A stable API in the same release line is already deprecating its tool API

`ChatClientRequestSpec.toolCallbacks(...)` (all overloads) is `@Deprecated` in Spring AI 2.1; the replacement is
`tools(Object...)`, which accepts the same `ToolCallback` instances (verified against the published bytecode). An
incubating line that deprecates its own tool-call entry point within one release is a signal about how fast the API
moves — and the agent line is planned to be merged into Spring AI 3.0 (May 2027).

### 3. The graph's cancellation reaches the tool, but not instantly

The agent graph runs its nodes on a **virtual thread**. `AgentRun.cancel()` interrupts the producer thread, and the
interruption reaches a tool that is blocked inside a suspend call after a short delay. A test that asserts on the
fact has to wait for it (`awaitInterrupted()`), because "cancelled" is a fact about the tool, not about the call.
Closing a run (`run.close()`) stops the tool the same way.

### 4. The interrupt/resume round trip works, with string values

`InteractionRequiredException(payload, runId)` and `resumeResult(runId, jsonString)` work with plain strings, so the
app can carry its own serializable value across the pause. The spike used `CheckpointFeature(InMemoryCheckpointStore)`
— an in-memory store, i.e. **no second persistence store**. Durability was deliberately left out: see
*Unsupported requirements*.

### 5. The app's canonical tools are typed in Koog's vocabulary, and that vocabulary is not exported

`:shared` declares Koog as `implementation`, so a JVM consumer that speaks about `Tool` / `ToolDescriptor` has to ask
for `koog-agents` itself. And `KoogJsonSchemaBuilder` — the app's own Koog-descriptor-to-JSON-Schema translation — is
typed in the **MCP SDK's** vocabulary (it returns an MCP `ToolSchema`), so the MCP SDK lands on the consumer's
classpath too.

This is a finding about the app, not about Spring: the canonical tools are app-owned *types*, but their shape is
spelled in two other frameworks' words. Any JVM-only consumer pays for it. The spike paid ~17 MiB and two extra
dependencies for it — and if Spring were adopted, the app would have to keep both vocabularies alive anyway.

### 6. The Kotlin graph DSL is pleasant, and its values are the app's problem

`modelGraphAgent(chatModel) { start then plan; transformingEdge(plan, approve, condition = …) }` reads well and the
branch condition is a plain function — the app's rule, applied to the app's catalogue. But the graph is generic over
its state type (`Agent<String, String>` here): values crossing a node boundary have to be serializable for a
checkpoint, so the app encodes its own DTOs as JSON text and decodes them at the next node. The framework's type
system buys the app nothing here; the app's own protocol does the work.

### 7. Gradle cannot resolve another project's configuration from a task

A task of one project may not resolve a configuration of another project (the resolution would happen without the
lock that makes it safe). The isolation check therefore reads the graphs through **probe configurations owned by the
checking project**, with the attributes of the target module's own runtime classpath copied onto the probe — so
`:shared`'s Android runtime is read *as* the Android runtime, and not as the JVM one. The rule itself is one prefix
test: no component whose group starts with `org.springframework` (or `org.springaicommunity`).

### 8. A close that only asks is not a close

`SpikeScope.close()` cancels the scope and calls `executor.shutdownNow()`, and that is not a shutdown:
`shutdownNow()` interrupts the threads that are running and drops the tasks that are queued, and it returns before any
of them has finished. A caller that saw the close return could not tell whether the scope still owned a running
thread — so the acceptance criteria of #3571, which claim a bounded shutdown, were not met by the code.

The JDK has the missing half in three lines: `awaitTermination(timeout, unit)` blocks until the executor has
terminated and answers with a boolean when the bound passes. The scope now waits (five seconds), and a shutdown that
did not happen is reported as a failure (`SpikeScopeShutdownException`) instead of being hidden. An interrupt of the
calling thread ends the wait at once, and the interrupt status is restored by hand — the JDK clears it when it
throws. The decision is in
`docs/decisions/2026-12-16-spike-scope-close-waits-for-its-threads.md`.

### 9. An interruption that carries only the writes loses the reads

The plan is the list of tool calls the model asked for in one turn, and a plan that
writes is interrupted for a human. The payload of the interruption carried only the
writes of that plan, because the writes are what the human is asked about — and a
plan that asked for a read *and* a write reached the human with the read already
gone. The resumed run executed what was left, so a run that was told to read and to
write did less than it was asked and reported an answer that covered both.

The fix keeps the plan whole: the payload carries the writes the question names and
the plan the question was built from. An approved write runs the whole plan; a
declined write runs the reads and skips the writes, because the human was asked
about the write and not about the read. Which calls write is still the catalogue's
answer (`SpringToolBridge.needsPermit()`) — there is no second classifier in the
spike, and the permit still names only the writes. The decision is in
`docs/decisions/2026-12-17-the-approval-payload-carries-the-whole-plan.md`.

## The isolation check

`:desktop-ai:verifySpringIsolation` resolves and reads five graphs — `:shared`'s `androidRuntimeClasspath`,
`jvmRuntimeClasspath` and `commonMainResolvableDependenciesMetadata`, and `:androidApp`'s `debugRuntimeClasspath` and
`releaseRuntimeClasspath` — and fails when any of them carries a Spring component. It also fails when a graph resolves
to nothing, because a check that passes over an empty graph is not a check.

The same step runs in CI (both the `quick` and the `tests` job), so the boundary is enforced by the pipeline and not
only by a comment in a build script.

## Unsupported requirements

These were **not** demonstrated by the spike, and the verdict below does not depend on them:

- **Advanced orchestration scenarios.** The spike ran a single tool loop with one branch. Branching over several
  outcomes, several specialised agents and nested workflows were not exercised — so the verdict below says nothing about
  them, and the question they belong to stays open rather than closed.
- **Durable cross-process resume.** The spike used the in-memory checkpoint store. Adapting `CheckpointStore` to Room
  was not attempted; the application's own proposal pipeline already persists the thing that must survive a pause
  (the proposal), and a framework checkpoint would have been a **second** store with the same job.
- **Per-profile credentials.** Not measured. The spike ran on an offline model. Spring's `ChatModel` is normally a
  singleton; per-request credentials would need a model that resolves the key per call, and nothing here proves that
  is cheap.
- **Provider / base-URL / API-key coverage** for the providers the app already configures: not measured — same reason.
- **Backpressure** on the event stream: not measured; the spike's tools are synchronous, so there was nothing to push
  back against.
- **Compose Desktop distribution impact**: measured only as classpath bytes, not as an installer or a packaged app.

## Verdict: no-go for the tool loop; advanced orchestration deferred

**No compelling advantage was demonstrated**, which is the outcome the issue names as "close as not planned".

1. **The gap the graph closes is already closed.** The two things Spring's agent line offers that the app's own loop
   does not are a durable interrupt and a UI-facing event stream. The app has both shapes already: the write that needs
   a human is a **proposal**, which Room persists and the UI already renders; and the app already owns its event
   stream for the built-in chat. Neither needed a framework to exist.
2. **Adoption would add a write-safety surface, not remove one.** Spring's confirmation channel is unreachable from the
   stable API (finding 1), so the app's permit would still have to be enforced — inside a second framework's callback,
   against a second set of type names.
3. **The API is moving.** 0.8.0 is an incubating line under a separate group id, its tool API is already deprecated in
   the stable line that ships alongside it, and the whole thing is planned to be merged into Spring AI 3.0 in May 2027.
   Code written against it now is code written against an API whose home is being dissolved — for a benefit that has
   not been shown.
4. **Two AI stacks are a cost, not a verdict.** Spring is JVM-only by construction, while the app's AI features are KMP,
   so Spring for "advanced desktop workflows" means two AI stacks, two tool-adaptation layers and two sets of bugs. That
   cost is worth paying if the framework pays for itself in a workflow the app's own orchestration cannot carry
   cheaply — and Kotlin Multiplatform does not require one orchestration implementation on all platforms, so ADK on
   Android and Spring AI on the desktop is a permissible direction rather than a contradiction.
5. **The cost is real but not decisive.** 17 MiB added to a 226 MiB desktop classpath, 9 MiB of it Spring's own. This
   alone would not decide it — and the size of the application or of the packaged distribution is not a criterion of the
   deferred question either.

## Follow-up plan

1. **Keep the application's rules app-owned, and the tool loop app-owned too.** No Spring dependency enters the
   application; `:desktop-ai` stays a spike module that nothing depends on. The question of a framework as the desktop
   advanced-orchestration engine is deferred, not answered — see the decision.
2. **If a workflow needs a durable interrupt, model it as a proposal.** The app's proposal pipeline already persists
   the pending decision, survives a restart and renders a human's answer — a framework checkpoint would duplicate it.
3. **Re-run this spike against Spring AI 3.0 (planned May 2027)**, with the same module and the same script, and
   re-answer the questions above. The interesting question then is whether the confirmation channel became reachable
   from the stable API: that is the one finding that would change the write-safety argument.
4. **Reconsider only for a JVM-only workflow that genuinely needs a graph** (branching, several specialised agents,
   nested workflows) — not for the tool loop, which the app already owns. The question to answer there is whether
   Spring AI Agent gives a substantial simplification over app-owned orchestration, with the application's catalogue,
   write permit, approval workflow, persistence and interaction protocol still owned by the application.

## Files

- module: `desktop-ai/` (sources, tests, `build.gradle.kts` with the two verification tasks)
- tests: `desktop-ai/src/test/kotlin/com/singularity/todo/desktopai/` — 29 tests, all `@Tag("fast")`
- decisions: `docs/decisions/2026-12-16-advanced-orchestration-stays-app-owned.md`,
  `docs/decisions/2026-12-16-spike-scope-close-waits-for-its-threads.md`,
  `docs/decisions/2026-12-17-the-approval-payload-carries-the-whole-plan.md`
