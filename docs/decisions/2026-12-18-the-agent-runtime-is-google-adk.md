---
title: 'The agent runtime is Google ADK, and the providers speak Chat Completions'
date: 2026-12-18
status: accepted
tags: [ai, adk, llm, kmp, providers]
issue: '#3777, #3778'
---

# The agent runtime is Google ADK, and the providers speak Chat Completions

## Context

The app had its own agent runtime: a hand-written loop over the model
(`core/ai/ToolCallLoop.kt`), a hand-written agent that wrapped it
(`feature/ai/AiAgentService.kt`) and a hand-written transport
(`core/llm/OpenAiCompletionPort.kt`). Three pieces of behaviour that every agent
runtime has — the rounds, the tool-call sequencing and the transport — were the
app's own code, and the app's own code was what had to be correct about them.

Two providers were to be connected at the same time: **MiniMax** and
**CommandCode**. Both are OpenAI-shaped, and both are reachable over a Chat
Completions route:

| Provider | Endpoint | Route | What the route answers without a key |
|---|---|---|---|
| MiniMax | `https://api.minimax.io/v1` | `POST /v1/chat/completions` | 401, "carry the API secret key in the 'Authorization' field" |
| CommandCode | `https://api.commandcode.ai/provider/v1` | `POST /provider/v1/chat/completions` | 401, "Invalid 'Authorization' header or token" |

CommandCode's `/v1/chat/completions` is **not** a route: it answers 404, "not a
registered API route". Its Chat Completions route lives under `/provider/v1`,
beside an Anthropic Messages route (`/provider/v1/messages`), an OpenAI Responses
route (`/provider/v1/responses`), a models route (`GET /provider/v1/models`) and
a route of its own (`POST /provider/v1/systemone`). The catalogue advertises
the routes supported by each model in `supported_endpoints`. The app offers
models compatible with Chat Completions; models available exclusively through
Anthropic Messages remain unsupported (#3788).

Connecting a provider "through maintained provider integrations" and keeping a
hand-written runtime are two different asks of the same change: the provider
integrations belong to an agent runtime, and the runtime that has to be
maintained is the one the app wrote.

Google ADK Kotlin publishes both halves:

- `com.google.adk:google-adk-kotlin-core:2.1.0` — the run loop, the tool-call
  sequencing, the run lifecycle and the cancellation;
- `com.google.adk:google-adk-kotlin-integrations-openai:2.1.0` — the maintained
  provider integration that speaks Chat Completions over `POST
  {baseUrl}/chat/completions` with a bearer key, with streaming and tool calls.

Both publish JVM and Android variants and a common metadata one. The core pulls
`com.google.genai:google-genai-kotlin:2.5.0`; the OpenAI integration speaks
Ktor, and the project already pins Ktor and the OkHttp engine.

## Idea

1. Keep the app's runtime and connect the two providers to it — the transport
   stays hand-written, and each provider gets its own integration.
2. Take ADK's runtime and its OpenAI-compatible integration, and keep the app's
   own contracts, tools, catalogue and policy on top of them.

## Decision

Option 2. **ADK is the agent runtime, and the app's contracts are the seam.**

**What ADK owns.** The run: the loop over the model, the tool-call sequencing,
the streaming of the answer, the run's lifecycle and its cancellation. The
transport: ADK's own OpenAI-compatible integration, which is what speaks to
MiniMax and CommandCode.

**What the app owns.** The contracts (`CompletionPort`, `TextGenPort`,
`AgentEvent`, `core/ai/AppTool`), the tool catalogue, the kill switches, the
provider configuration, the settings, the transcript and the usage accounting.
The boundary is `core/adk`, and nothing of ADK's shape reaches a caller: ADK's
events are translated into the app's `AgentEvent`s by `AdkEventBridge`.

**Where ADK lives.** The artifacts are declared in `jvmAndroidMain`, not in
`commonMain`. ADK publishes JVM and Android variants and the adapter that
speaks it is JVM-and-Android bytecode, so an ADK type never reaches a
`commonMain` contract — the contracts stay multiplatform, and the runtime is
where the platform is.

**The provider configuration.** The endpoint and the model are the user's
settings; the key is the active profile's, read per request, because the profile
can change while the app runs. The two new endpoints are declared in
`config/app-config/parts/Llm.pkl` (`minimaxBaseUrl`,
`commandCodeBaseUrl`) and are the defaults of the two new entries in
`core/llm/LlmProvider.kt`.

**The app's own bound survives.** ADK's default budget is 500 model calls. The
app's was four rounds of tool calls and one closing call that answers without
tools. `AdkTextGen` sets both `maxSteps` and `RunConfig.maxLlmCalls` to
five. The `BeforeModelCallback` strips the tools from the fifth request, and
its paired `AfterModelCallback` rejects a tool call in the closing response
before ADK can dispatch it. This keeps both the advertised tools and the
actual execution within the application's bound.

**What was deleted.** The app's own runtime: `core/ai/ToolCallLoop.kt`,
`feature/ai/AiAgentService.kt`, `core/llm/OpenAiCompletionPort.kt`, and the
contract types that only the hand-written loop needed
(`ModelStreamFrame`, `ToolExecutionResult`, `ToolCall`). The Koog-removal
ADR (`2026-12-16-koog-removal-migration`) stays in force: the model contract,
the tool contract and the app's ownership of them are unchanged. Only the two
artifacts it named as the transport and the loop are now ADK's.

## Rationale

The runtime is the part of an agent that is hard to get right and easy to get
wrong quietly. The app's loop had to decide when a tool call was finished, what
the model was told when a tool failed, when the model was stopped from calling
tools, and what a cancelled turn looked like — and every one of those answers
was a decision the app had to keep making and re-deciding as providers
diverged. ADK has made those decisions against a wider set of providers, and
its OpenAI-compatible integration is the maintained answer to "how does one
reach MiniMax and CommandCode", which is the question #3777 asked.

Keeping the app's contracts is what makes this a swap rather than a rewrite.
`AppTool` is the tool contract; `CompletionPort` is the question-and-answer
contract; `TextGenPort` is the turn contract; `AgentEvent` is the vocabulary
the chat screen already speaks. The MCP server, the model-powered tools and the
chat screen do not know that a runtime changed underneath them, and the tests
that drove them still drive them.

The endpoint was the one place where a provider's own shape could have leaked
into the app. It does not: the app knows a base URL and a model, and ADK's
integration knows that a base URL is a Chat Completions route. CommandCode's
`/provider/v1` prefix and MiniMax's `/v1` are the same shape of thing —
a base URL — and neither reaches a commonMain contract.

The Anthropic Messages gap is stated rather than papered over: CommandCode
serves Claude models over `/provider/v1/messages`, and ADK 2.1.0's
OpenAI-compatible integration speaks Chat Completions only. Those models are
therefore reachable only over a route the app does not speak yet. Saying so in
the ADR is what stops the gap from being discovered as a bug.

## Consequences

- ADK is a runtime dependency of `:shared` on the JVM and Android source sets.
  It brings `com.google.genai:google-genai-kotlin` and a Ktor client of its own
  into the graph.
- On Android the weight is larger than the runtime itself: ADK's Android
  artifact depends on `androidx.appsearch:appsearch`, and that brings
  `google-auth-library-oauth2-http`, `google-http-client-gson` and
  `auto-service-annotations` with it. The app does not use appsearch — ADK's
  core does — but the graph does, and an Android build pays for it.
- The app's own runtime is gone, and with it the tests that tested it. The
  behaviour it had is now tested against a real endpoint:
  `shared/src/jvmTest/.../core/adk/AdkRuntimeTest.kt` speaks to a local
  `com.sun.net.httpserver` Chat Completions endpoint and watches the route,
  the bearer key, the streamed text, the tool call and its id, the round bound
  and the failures.
- ADK's transport owns up to two retries per model call. Actual retries are
  reported via the per-attempt public headers callback; see
  `2026-12-18-the-model-catalogue-and-the-retries-live-next-to-the-runtime.md`.
- The Android APK packages the ADK dependency graph. Google API/auth JARs
  contain duplicate Java classpath indexes (`META-INF/INDEX.LIST`), which are
  unnecessary for dexed classes. The Android packaging block excludes that
  resource and merges `META-INF/DEPENDENCIES` from Apache HTTP JARs to retain
  both dependency reports.
- The provider's key is read per request, and the endpoint is the user's
  setting — so a profile switch mid-turn changes the key of the *next*
  request, not the running one.
- ADK's streaming transport ends a request by a header timeout, which is a
  coroutine delay: a test that speaks to a real socket must run it on a real
  dispatcher, because a test's virtual clock would make a ten-minute timeout
  due at once. `AdkRuntimeTest` says so where it does it.
- The Claude models on CommandCode are not reachable through this transport.
- `KoogRemovalGateTest` still watches for Koog; its message now names the ADK
  runtime and the app's ports instead of the deleted transport.

## Links

- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/adk/AdkRuntimeTest.kt`
- `shared/src/jvmMain/kotlin/com/singularity/todo/core/di/AiToolsModule.jvm.kt`
- `shared/src/androidMain/kotlin/com/singularity/todo/core/di/AiToolsModule.android.kt`
- `config/app-config/parts/Llm.pkl`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/LlmProvider.kt`
- `docs/decisions/2026-12-16-koog-removal-migration.md`
- `docs/decisions/2026-10-22-the-chat-can-call-tools.md`
