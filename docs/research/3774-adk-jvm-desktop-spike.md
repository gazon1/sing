# 3774 — Google ADK for Kotlin on JVM Desktop: what the spike proved, and the verdict

Status: research recorded 2026-12-18 (branch `3774`).
Outcome: **no-go for now — defer.** ADK Kotlin Core runs on the desktop's own JVM, streams, cancels and
fails tools the way the application expects, and the existing `AppTool` definitions drive it without a second
tool catalogue. What it does not do is reach the application's providers: ADK bundles one model integration
(Google's), and every provider the application supports — OpenAI, OpenAI-compatible, Anthropic-compatible,
Ollama, custom base URL — has to be re-implemented as an ADK `Model` before ADK can be used at all. What is
left of ADK after that is an orchestration layer the application already owns in ~200 lines, and the price of
carrying it is **+71.2 MiB and +110 artifacts (+36 %) on the shipped desktop classpath**, mostly gRPC and
Google Cloud.

The parent epic is #3773; the Spring AI comparison this reopens is #3685 / #3571.

## Question

Can Google ADK for Kotlin be the agent runtime on **both** Android and JVM Desktop, driving the application's
own `AppTool` contracts, without a second tool catalogue, without a second persistence store, and without
changing what the user is charged in download size and memory?

## What was built

The spike is an **isolated JVM source set of the desktop module** —
`desktopApp/src/jvmTest/kotlin/com/singularity/todo/spike/adk/` — plus one **test-only** dependency and one
measurement task. No production file was touched: `TextGenPort`, `AgentEvent`, `AppTool`, `JsonTool`,
`McpToolCatalog`, `ToolCallLoop` and `AiAgentService` are exactly as they were.

| File | What it is |
|---|---|
| `AdkSchemaBridge.kt` | the app's JSON Schema <-> ADK `Schema` |
| `AdkToolBridge.kt` | `AppTool` -> ADK `BaseTool` |
| `AdkModelBridge.kt` | the app's `CompletionPort` -> ADK `Model` |
| `AdkEventBridge.kt` | ADK `Event` -> the app's `AgentEvent` |
| `AdkTextGen.kt` | the app's `TextGenPort` answered by an ADK agent |
| `SpikeFakes.kt` | a scripted transport, a silent transport, a tool, an agent |
| `AdkSpikeAgentRunTest.kt` | the behaviour checks (8) |
| `AdkSpikeRealToolsTest.kt` | the application's own tools through the real Koin graph (2) |
| `AdkSpikeIsolationTest.kt` | what the desktop classpath does and does not carry (1) |
| `AdkSpikeSchemaTest.kt` | the schema crossing, both ways (2) |
| `AdkSpikeBenchmark.kt` | the measurement (`:desktopApp:adkSpikeBenchmark`) |

The dependency is declared as `testImplementation(libs.google.adk.kotlin.core)` in the **top-level**
`dependencies {}` block of `desktopApp/build.gradle.kts`, and not in the module's `sourceSets { test { ... } }`
block: that block's handler is the project's own, so an `implementation` written there lands on the shipped
runtime classpath. The spike therefore cannot reach the artefact even by accident.

## The artifact as published

| What | Value | Where it comes from |
|---|---|---|
| Coordinate | `com.google.adk:google-adk-kotlin-core:2.1.0` | Maven Central |
| JVM artifact | `google-adk-kotlin-core-jvm-2.1.0.jar`, 5.42 MiB | the resolved test classpath |
| Published line | 0.1.0-rc.1 -> 0.2.0 -> 1.0.0 -> 2.0.0 -> **2.1.0** (the latest at the time of the spike) | Maven Central |
| Licence | Apache-2.0 | the POM |
| Toolchain | compiles and runs against the repository's Kotlin **2.5.0** and coroutines **1.11.0** — the versions the application already resolves | the resolved graph |
| Android side | the same coordinate publishes an Android variant; **it was not resolved and is not on the desktop classpath** | the isolation test |

The version is pinned to the published coordinate and was checked against the repository's own toolchain —
Kotlin 2.5.0, JVM toolchain 21, Gradle 9.9.4 — rather than copied from an Android sample. ADK 2.1.0's
Kotlin metadata is compatible with the repository's compiler: the spike compiles with no language-level
workaround and no downgraded dependency.

## The adapter — and what it does *not* re-implement

The bridge is thin on purpose. The tool's **name, description, argument schema and execution** all come from
the application's own `AppTool`; the adapter only changes the shape. There is no second catalogue, no second
schema source and no second copy of any tool's logic.

- **Schema.** ADK 2.1.0's `Schema` is rich — type, properties, items, required, description, enum, format,
  nullable, default, `anyOf`, title, pattern, bounds (`minimum`/`maximum`, `minLength`/`maxLength`,
  `minItems`/`maxItems`) and `additionalProperties` — and the application's JSON Schema crosses **whole** in
  both directions (proved by `AdkSpikeSchemaTest`). This is worth stating precisely, because it was **not**
  true of the 0.2.0 line, whose schema was a lossy subset; the lossiness was a property of that old version,
  not of ADK.
- **Tools.** `AdkToolBridge` derives the `FunctionDeclaration` from `AppTool.definition.parametersJsonSchema`
  and calls `AppTool.execute`. A failed tool is reported back to the model with the **application's own
  wording** ("The tool failed: ...", and "The arguments did not fit the tool ..." for arguments the tool's own
  decoder rejects), so a tool fails under ADK exactly as it fails under `ToolCallLoop`. `CancellationException`
  is re-thrown, never dressed up as a tool failure.
- **Model.** ADK asks a model for content; the application asks an OpenAI-compatible endpoint through its own
  `CompletionPort`. `AdkModelBridge` is the seam: the provider, the base URL, the model and the credentials
  stay where the application keeps them (settings and secure storage), and the request ADK builds is
  translated into the application's own request shape. **Nothing in it knows about Gemini, Vertex or the GenAI
  SDK** — that is the finding, not an omission.
- **Events.** ADK's events become the application's `AgentEvent`s: text parts become text deltas, a function
  call becomes a running tool call, the function response that follows becomes the same call completed or
  failed. ADK reports a call and its result in two events; the application's contract asks for one call with a
  status that changes, so the bridge remembers the calls it has seen.
- **Turn.** `AdkTextGen` is the application's `TextGenPort` answered by an ADK agent. The turn ends when the run
  ends: a run that was cancelled or that failed ends **without** `AgentEvent.TurnCompleted`, exactly as the
  application's own runtime ends a turn that did not finish.

## What the spike proved

Thirteen offline checks, no credentials, no network
(`./gw :desktopApp:test --tests 'com.singularity.todo.spike.adk.*'`):

| Requirement | What was proved | Where |
|---|---|---|
| JVM artifact / toolchain | the desktop's own JVM test environment resolves the **JVM** artifact; no Android artifact, no Firebase, no ML Kit, no Play Services on the classpath | `AdkSpikeIsolationTest` |
| Streaming | the text of a turn arrives as deltas, **in order and once** | `AdkSpikeAgentRunTest` |
| Tool events | a call is reported `RUNNING`, then `COMPLETED`; the tool really ran | `AdkSpikeAgentRunTest` |
| Cancellation (model) | a turn cancelled while the model produces ends **without** a completion event | `AdkSpikeAgentRunTest` |
| Cancellation (tool) | a turn cancelled while a tool runs stops the tool and the turn | `AdkSpikeAgentRunTest` |
| Tool error | a failing tool is reported to the model as an error, in the application's wording, and the turn goes on | `AdkSpikeAgentRunTest` |
| Malformed arguments | a tool called with arguments it cannot read fails — and **no other tool runs** | `AdkSpikeAgentRunTest` |
| Profile switch mid-turn | the model is resolved **for every model call**, so a profile that changes during a turn is seen | `AdkSpikeAgentRunTest` |
| Per-call model resolution | a run cannot keep a model it no longer has | `AdkSpikeAgentRunTest` |
| Real tools | the application's own `get_task` (READ_ONLY) and `create_task` (PROPOSAL_WRITE), resolved from the real Koin graph, run through the adapter — and the write **stays a proposal**: no task is created | `AdkSpikeRealToolsTest` |
| Schema | the application's schema crosses into ADK whole, and comes back with the same constraints | `AdkSpikeSchemaTest` |
| Write policy | the catalogue's `WriteBehavior` is unchanged by the adapter; the proposal remains the application's to apply | `AdkSpikeRealToolsTest` |
| Tool count | the run makes exactly the calls the script asked for — a read and a write — and nothing else | `AdkSpikeRealToolsTest` |

Behaviourally, ADK is a **pass**. Nothing in the run semantics, the cancellation semantics or the tool-error
semantics blocked the experiment.

## What the spike could not prove

- **No live provider.** No credential was used and no network call was made; the transports are scripted. The
  adapter's translation of a *real* provider's answer into ADK's request shape is therefore unverified
  against a live endpoint.
- **The packaged artefact was not built.** The distribution delta below is measured as **resolved classpath
  bytes**, not as a built `.deb`/`.dmg`; compression and the jpackage layout are not included.
- **The Android side was not touched.** The Android variant of the same module was never resolved and the
  Android runtime was never exercised. The verdict below is a verdict about the **desktop**, and about the
  shared-runtime question that the desktop answer informs — it is not a proof that ADK runs on Android.
- **ADK's own persistence was not used.** The spike runs `InMemoryRunner` with an in-memory session service,
  which is what the issue requires; ADK's session/checkpoint stores were not evaluated.
- **No backpressure measurement.** ADK's `StreamingMode.SSE` gives a flow, not a bounded buffer; how ADK
  behaves against a slow consumer was not measured, because the application's own flow has no such contract
  either.

## Packaging and cost

The shipped desktop runtime classpath resolves **199.4 MiB** today. Adding the ADK dependency adds:

| | |
|---|---|
| new artifacts | **110** |
| new bytes | **+71.2 MiB (+35.7 %)** |
| of which ADK's own jar | 5.42 MiB |
| heaviest arrivals | `grpc-netty-shaded` 10.08 MiB, `grpc-xds` 9.62 MiB, `byte-buddy` 8.60 MiB, `google-adk-kotlin-core-jvm` 5.42 MiB, `conscrypt-openjdk-uber` 4.32 MiB, `google-genai-kotlin-jvm` 3.01 MiB, `guava` 2.88 MiB, `google-cloud-storage` 1.43 MiB + protos |

Two things about that set are worth naming. First, it is **not only additions**: ADK 2.1.0 forces
`atomicfu-jvm` 0.28.0 -> 0.33.0 and `ktor-client-websockets` 3.0.0 -> 3.0.3, and it brings Jackson **3.0.3**
alongside the 2.22.0 the application already uses. Second, most of the weight is a **Google Cloud / gRPC
stack** (`grpc-xds`, `conscrypt`, `google-cloud-storage`, the monitoring protos) that comes from the ADK
module's own dependencies, not from anything the desktop application uses.

The runtime cost, measured in the desktop's own JVM (`:desktopApp:adkSpikeBenchmark`, JVM 21.0.11, 6 peak
threads), with the same scripted transport on both sides:

| | the application's own runtime | ADK | ADK over the app |
|---|---|---|---|
| cold turn | 229 ms | 272 ms | **+43 ms** |
| warm turn | 0 ms | 2 ms | **+2 ms** |
| heap after the turn | +402,160 B | +6,605,472 B | **+6.20 MiB** |
| classes loaded | 510 | 926 | **+416** |

The cold figure is noisy — an earlier run of the same task measured 152 ms / 241 ms (+89 ms) on a busier
machine — but the order of magnitude is stable: **tens of milliseconds on the first turn, ~6 MiB of heap and
~400 classes held afterwards, and 71 MiB on the disk.**

## Providers, models, credentials

The application's providers are `OPENAI`, `OPENAI_COMPATIBLE`, `ANTHROPIC_COMPATIBLE`, `OLLAMA` and `CUSTOM`
(the last one being the user's own base URL). ADK 2.1.0 ships **one** model integration: Google's
(`google-genai-kotlin`, Gemini/Vertex). There is no ADK model for an OpenAI-compatible endpoint, no ADK model
for an Anthropic-compatible endpoint, no ADK model for Ollama and no ADK model for a custom base URL.

The spike therefore implemented the missing piece itself — `AdkModelBridge`, the application's `CompletionPort`
presented to ADK as a `Model`. That is exactly the seam the application would keep in any case, and it has a
sharp consequence: **with the app's providers, ADK contributes orchestration and nothing else.** The provider,
the base URL, the model and the credentials never enter ADK's world; ADK asks for content and the
application's own transport answers. The same is true of the credentials: they stay in the application's
secure storage and profile-aware resolution, and the spike's tests show that the model is resolved **per
model call**, so a profile that changes during a turn is seen by the next call — a run cannot silently keep
another profile's model, and nothing is captured in a singleton or logged.

Other limits found in ADK 2.1.0 and recorded rather than papered over:

| Limit | What it means for the application |
|---|---|
| no model catalogue | `TextGenPort.listModels` cannot be served by ADK; the adapter returns a failure and the application's own endpoint keeps listing models |
| `Model.connect()` throws | the live/bidirectional model type is not available |
| no plan events | `AgentEvent.PlanUpdated` has **no counterpart**; the application's plan stays app-owned |
| partial events are not stored | ADK keeps only the non-partial events, so the closing event must repeat the whole text of a streamed turn — and because the application's contract counts text as an *addition*, the event bridge has to suppress that repeat (a bridge that did not would show the answer twice) |
| `RunConfig.maxLlmCalls` defaults to 500 | the application's own loop stops at `maxRounds = 4`; the bound has to be set explicitly |

## Cancellation and shutdown

Cancellation propagates: the runner is coroutine-only, and cancelling the flow while the model is producing or
while a tool is running ends the run promptly, stops the tool, and emits **no** `TurnCompleted`. A cancelled
turn is a turn that did not finish, and the application says so the same way it says so for its own runtime.

ADK owns **no threads and no timers** in the spike's configuration — the runner is a coroutine flow, and the
session service is in-memory — so desktop process shutdown leaves nothing running: there is no agent-owned
work to reap. The corollary is that ADK's own session store, in a production configuration, would be a second
place where a conversation lives — which the issue forbids and which the application's Room transcript,
proposal and usage stores already do.

## Isolation

| Claim | Proof |
|---|---|
| ADK is not on the shipped desktop runtime | `:desktopApp:dependencies --configuration runtimeClasspath` resolves **0** `com.google.adk` entries; `testRuntimeClasspath` resolves them |
| no Android-only family reaches the desktop | `AdkSpikeIsolationTest` fails if any `firebase` / `mlkit` / `play-services` artifact is on the desktop test classpath |
| the app's contracts are untouched | `TextGenPort`, `AgentEvent`, `AppTool`, `JsonTool`, `McpToolCatalog`, `ToolCallLoop`, `AiAgentService` are unmodified; the spike is a test source set |
| no second tool catalogue | the adapter reads `AppTool.definition` and calls `AppTool.execute`; the write behaviour still comes from `McpToolCatalog` |

## Licensing and provenance

ADK 2.1.0 is **Apache-2.0**, so the repository's licence boundary (`scripts/check-pro-licence-boundary.py`,
which denies only `ru.ok.tracer`) is satisfied. Shipping it would add the ordinary Apache-2.0 attribution
obligation to the distribution's `NOTICE`, which today attributes only Tasks.org and Orgzly — a mechanical
task, but a real one, and a reminder that a dependency is also a licence obligation. No credential, endpoint or
key was written into source, resources, fixtures or logs at any point.

## Comparison

### Against the application's own runtime

| | the application's own `ToolCallLoop` | ADK |
|---|---|---|
| size | ~200 lines, no dependency | a framework plus 110 artifacts and 71 MiB |
| platforms | Kotlin Multiplatform — the same code on Android and Desktop | JVM and Android variants, but two integrations to keep in step |
| providers | the application's own — OpenAI, Anthropic-compatible, Ollama, custom base URL | one bundled (Google); everything else is an adapter the application writes anyway |
| persistence | Room — transcript, proposals, usage, one store | its own session model, which would be a second store |
| write safety | the application's proposal pipeline | the application's, if the adapter carries it — it does |
| streaming | text deltas, tool statuses, `TurnCompleted` | the same, once the bridge exists |
| plan | `AgentEvent.PlanUpdated` | no counterpart |
| what it costs | 0 | +71.2 MiB, +6.2 MiB of heap, +416 classes, +43 ms on the first turn |

The application already owns, in `commonMain`, everything the spike had to bridge to make ADK behave: a
tool loop, a tool contract, a model transport, an event contract and a turn that ends. ADK does not remove any
of that — it wraps it.

### Against the Spring AI spike (#3685 / #3571)

Both verdicts are **no-go**, and they fail for different reasons, which is the useful part:

| | Spring AI 0.8.0 (#3685) | ADK Kotlin 2.1.0 (this spike) |
|---|---|---|
| verdict | no-go | no-go |
| decisive reason | the confirmation channel is unreachable from the stable API — adopting the graph would **add** a write-safety surface | the app's providers cannot be reached through the framework; the adapter that makes them reachable leaves ADK with nothing to add |
| distribution cost | +17 MiB on a 226 MiB classpath | +71.2 MiB (+36 %) on a 199.4 MiB classpath |
| platforms | JVM-only by construction | KMP — a shared runtime is conceivable, which is why the question was worth reopening |
| durable interrupt | the application's proposal pipeline already is the durable interrupt | the same: Room's proposals are the durable interrupt, and ADK's session model would duplicate them |
| licence | Apache-2.0 | Apache-2.0 |

ADK is the heavier of the two and has the harder provider problem. It has two things Spring did not: it is
Kotlin Multiplatform (so the *idea* of one runtime for both platforms survives), and it is Apache-2.0 from a
vendor whose agent tooling will keep being developed. Neither makes it worth 71 MiB today.

## Go / no-go

**No-go for both platforms, for now.** The blocker is not that ADK is Android-only — it is not, and the JVM
artifact runs on the desktop's own JVM — and it is not behavioural correctness, which passed every check. The
blockers are, in order of weight:

1. **Provider coverage.** Reaching the application's providers requires writing the model's integration the
   application already has. ADK then contributes orchestration only, against a loop the application already
   owns in `commonMain` for both platforms.
2. **Cost.** +71.2 MiB and +110 artifacts (+36 %) on the shipped desktop distribution, +6.2 MiB of heap,
   +416 classes, +43 ms on the first turn — for the orchestration alone, and with a Google Cloud / gRPC stack
   arriving in an application that has no use for it.
3. **A second store.** ADK's session and planning model duplicates Room's transcript, proposal and usage
   stores — a second source of truth for the same conversation, which the issue forbids and which the
   application's own proposal pipeline already covers.
4. **Contract mismatches.** No plan events, no model catalogue, `connect()` throws, and the streamed-text
   duplication rule that any adapter must implement by hand.

The spike's code stays in the tree, test-only, as the measurement and as the thing to re-run.

## The smallest next step

**Do not adopt ADK now; re-run this spike when the reason to adopt changes.** Two triggers are worth
watching, and both are cheap to check:

1. **ADK ships a non-Google model integration** — an OpenAI-compatible model, or a documented way to point a
   bundled integration at a custom base URL. Then the adapter in `AdkModelBridge` is no longer needed, the
   provider story changes, and the 71 MiB buys a runtime that talks to the user's endpoint. Until then the
   adapter is the whole of ADK's value here.
2. **A caller needs a runtime feature the application's loop does not have** — multi-agent delegation, a
   planner, a vector store, a resumable multi-session run. Then the question is worth reopening with the
   same measurements; the tool catalogue and the write policy would still be the application's, and the
   transport would still be the application's `CompletionPort`.

Until one of those happens, the answer to #3773's question — "can ADK be the shared Android and Desktop
runtime?" — is **no: not at a price this application should pay**. The orchestration stays app-owned, exactly
as the Spring AI spike concluded (its ADR, *advanced-orchestration-stays-app-owned*, landed with #3685).

## Reproduction

```bash
# the spike's suite (offline, no credentials)
./gw :desktopApp:test --tests 'com.singularity.todo.spike.adk.*' -Pcoverage.enabled=false

# the measurement (cold/warm turn, heap, classes — app runtime against ADK)
./gw :desktopApp:adkSpikeBenchmark

# the isolation proof: the shipped runtime classpath has no ADK in it
./gw :desktopApp:dependencies --configuration runtimeClasspath
./gw :desktopApp:dependencies --configuration testRuntimeClasspath
```

## Sources

- Maven Central — `com.google.adk:google-adk-kotlin-core:2.1.0` (the POM: licence, dependencies, versions)
- The 2.1.0 sources jar — `BaseTool`, `Model`, `LlmRequest`/`LlmResponse`, `Event`, `InMemoryRunner`,
  `RunConfig`, `StreamingMode`, `Schema`
- The repository — `shared/src/commonMain/kotlin/com/singularity/todo/core/ai/ToolCallLoop.kt`,
  `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/contract/`,
  `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/LlmProvider.kt`
- #3685 / #3571 — the Spring AI Desktop spike: its issue carries the measured cost and the no-go verdict
