---
name: singularity-todo-ai-agent
description: 'AI agent architecture for the Singularity Todo KMP app. Use when building or changing the in-app agent: the TextGenPort and CompletionPort contracts, the ModelResolver, the ADK runtime that runs the tool rounds, the kill switches, the tool recording, or the OpenAI-compatible transport that reaches MiniMax, CommandCode and OpenAI. Covers what the app owns and what Google ADK owns.'
---

# AI Agent — the app's contracts over ADK's runtime

The agent's **runtime** is Google ADK; the agent's **contracts** are the app's. This skill
says which is which and where each one lives.

## What is whose

**ADK owns** the run: the loop over the model, the tool-call sequencing, the streaming of the
answer, the run's lifecycle and its cancellation. ADK's OpenAI-compatible integration owns the
transport: it speaks `POST {baseUrl}/chat/completions` with a bearer key, with streaming and
tool calls.

**The app owns** the contracts (`TextGenPort`, `CompletionPort`, `AgentEvent`,
`core/ai/AppTool`), the tools, the model catalogue, the kill switches, the provider
configuration and the transcript.

The boundary is `core/adk`. Nothing of ADK's shape reaches a caller: ADK's events are
translated into the app's `AgentEvent`s by `AdkEventBridge`.

## The pieces

```
TextGenPort (core/llm)
    └── AdkTextGen (core/adk) ── the agent: LlmAgent + InMemoryRunner over the tools
    └── UsageRecordingTextGen ── wraps a delegate, records token usage
    └── FakeTextGen ── in-memory placeholder (tests)

CompletionPort (core/llm/contract) ── how the model is asked a question
ModelResolver (core/llm) ── which model is asked
AppTool (core/ai) ── what the model may do
AdkProvider (core/adk) ── the endpoint, the model and the key, resolved per request
```

## The contracts — `core/llm/contract/`

| Type | What it is |
|---|---|
| `ChatMessage` | `System`, `User`, `Assistant` — the text of a question and its answer |
| `ToolDefinition` | `name`, `description`, `parametersJsonSchema` — what the model request carries |
| `ModelId` | `provider` + `model` — both plain strings, no vendor enum |
| `CompletionPort` | `complete(messages, model)` — one answer, no tools |

`CompletionPort` answers a **question**: a persona and a request, and the answer as text. The
model-powered tools ask the model questions of their own, and they read the whole answer. The
agent's own turns do **not** come through this port — they are runs, and they go through
`TextGenPort`.

## The turn — `core/adk/AdkTextGen.kt`

One chat turn, in app terms:

1. the message goes to the model, with the tools' definitions offered;
2. if the model answered without calling a tool, the turn is over;
3. if it called tools, they run, their results go back to the model, and the model is asked
   again;
4. after **four** rounds of tool calls the model is asked once more with **no** tools and the
   turn ends.

Steps 1–4 are ADK's: `LlmAgent`, `InMemoryRunner` and `RunConfig`. The app owns two things
about them:

- **The bound.** ADK's default budget is 500 model calls. The app's is four rounds and one
  closing call, so `maxSteps` and `RunConfig.maxLlmCalls` are both five, and
  `RoundBound` (a `BeforeModelCallback`) strips the tools from the fifth request: a model that
  returns a function call at the bound is rejected by `AfterModelCallback`
  before ADK dispatches the call.
- **The vocabulary.** `AdkEventBridge` turns ADK's events into the app's `AgentEvent`s:
  `TextDelta`, `ToolCallUpdated`, `TurnCompleted`.
- **Retries.** ADK 2.1.0 owns two retries per model call. Use the public
  `withHeadersProvider` callback via `AdkRetryingModel` to report actual retry
  attempts as `AgentEvent.Retry`. ADK stops retrying when SSE data arrives.
  Keep the request key fixed for its entire lifetime.
- **Memory.** `AdkSessionService` retains live ADK events, including tool calls.
  Room stores the local text transcript. Seed an absent session from at most
  12 recent messages (200 characters each), preserving the conversation id.
  Restoring a backup or restarting can restore text, without replaying tool
  events. The session key includes the conversation's scoped owner. Room
  conversation identity changes release deleted or reassigned sessions; a
  one-shot turn owns its temporary store. Chat history does not synchronize
  through the Sync Engine.

### How a turn ends

The run decides, not the caller. A run that ends normally emits `TurnCompleted`; a run that
failed or was cancelled does not. A provider error is therefore **not** an event — it is the
absence of the completion event, and the failure itself is thrown as an `LlmFailure`.

ADK asks `AdkToolErrorHandler` to word ordinary tool failures under
`FunctionTool.ERROR_KEY`, so the model can continue. A cancellation in the
cause chain is rethrown. `AdkTextGen` propagates cancellation from the runner
through the merged event flow to the turn, without a tool failure result,
another model call or `TurnCompleted`.

## The provider — `core/adk/AdkProvider.kt`

| What | Where |
|---|---|
| The endpoint and the model the settings ask for | `OpenAiConfig` / `SettingsModelResolver` |
| The key of the **active profile** | `ProfileAwareSecureStorage` |
| The endpoint of each provider | `config/app-config/parts/Llm.pkl` |
| Which providers exist | `core/llm/LlmProvider.kt` |
| The endpoint's model list | `ModelCatalogPort` / `AdkModelCatalog` |
| A request that failed | `LlmFailure` (kind + status; never the key or the request body) |

The configuration is resolved **per request**, not once at construction: the key belongs to the
profile, and the profile changes while the app runs. A transport that captured the key at
construction would keep talking to the profile the user has left. The chat
turn resolves the model from the same captured config as its endpoint and key,
using the chosen catalogue identifier unless a model kill switch applies.

### The providers and their routes

Every provider the app reaches speaks **Chat Completions**:

| Provider | Base URL |
|---|---|
| OpenAI | `https://api.openai.com/v1` |
| MiniMax | `https://api.minimax.io/v1` |
| CommandCode | `https://api.commandcode.ai/inference/v1` |

CommandCode's prefix is `/inference/v1`, not `/v1` — its `/v1/chat/completions` is not a
route. It also serves an Anthropic Messages route for the models that speak it; ADK's
OpenAI-compatible integration does not, so those models are not reachable yet.

### Kill switches

Both are read from `RemoteConfigPort`:

- `mcpToolFlags` — a tool whose flag is `false` is not offered to the model at all
  (`core/ai/AiToolFilters.kt`; a **missing** flag means enabled — the switch fails open);
- `modelFlags` — a model switched off (`model.gpt-4o` → `false`) falls back to the cheapest model
  that answers (`core/llm/ModelResolver.kt`).

### Tool recording

Each tool is wrapped in a `RecordingTool` when a `ToolCallRecorder` is bound. The wrapper is
transparent — the model sees the same name, description and arguments — and reports the call with
source `IN_APP`. The MCP server records at its own dispatch boundary, with source `MCP`; the two
share one event schema so the report reads both.

## Asking the model a question — `core/llm/LlmAnswer.kt`

Most model-powered tools ask the same shape of question — a persona and a request — and want the
answer as text. That is one extension function:

```kotlin
val text =
    completionPort.answer(
        systemPrompt = Prompts.refineSystem,
        userPrompt = Prompts.refineUser(args.currentTitle, args.description),
        models = models,
    )
```

It resolves the model through the `ModelResolver` and passes **no** tools: a tool that asks the
model a question is a question, not a turn.

## DI (Koin 4.x, pure DSL)

```kotlin
single<AdkProvider> { AdkProvider(get(), get()) }
single<CompletionPort> { AdkCompletionPort(provider = get()) }
single<ModelResolver> { SettingsModelResolver(get(), get()) }
single<ModelCatalogPort> { OpenAiModelCatalog() }
single<List<AppTool>> { listOf(get<RefineTaskTool>(), /* … */) }
single<TextGenPort> { UsageRecordingTextGen(AdkTextGen(/* … */), get(), get(), get()) }
```

`AiToolsModule.{jvm,android}.kt` hold these. The tool list is an explicit `listOf(…)` in the DI
module, not a `getAll()`: the tools are `AppTool`s with a common supertype, and an explicit list
keeps the offer to the model visible in one place. See `singularity-todo-ai-tool`.

ADK's artifacts live in `jvmAndroidMain`, not in `commonMain`: an ADK type must never reach a
`commonMain` contract.

## Testing

- `FakeChatEndpoint` (`shared/src/jvmTest/.../core/adk/FakeChatEndpoint.kt`) — a local
  `com.sun.net.httpserver` Chat Completions endpoint with scripted answers;
- `AdkRuntimeTest` (`shared/src/jvmTest/.../core/adk/`) — the runtime against that endpoint: the
  route, the bearer key, the streamed text, the tool call and its id, the round bound, the
  failures;
- `FakeCompletionPort` (`shared/src/commonTest/.../feature/ai/tools/FakeCompletionPort.kt`) — a
  `CompletionPort` that records the messages it was given and answers with a canned text;
- `FakeTextGen` (`shared/src/test/fakes/`) — a `TextGenPort` placeholder.

Two things to know when a test speaks to a real socket:

- **The transport retries.** A rate-limited or failed request is attempted three times, so a
  scripted refusal must be scripted for every attempt.
- **The timeout is a delay.** ADK's streaming transport ends a request by a header timeout, which
  is a coroutine delay — and a test's virtual clock makes a ten-minute delay due at once. Run the
  call on a real dispatcher (`withContext(Dispatchers.IO)`), or the request is ended before the
  answer comes back.

No test needs the internet, an API key, or a provider.

## What came before

- The former hand-written runtime (`ToolCallLoop`, `AiAgentService` and
  `OpenAiCompletionPort`) was removed in the ADK migration. The ADR is
  `docs/decisions/2026-12-18-the-agent-runtime-is-google-adk.md`.
- The framework that sat before that (Koog) is gone too: the ADR is
  `docs/decisions/2026-12-16-koog-removal-migration.md`, the earlier decision
  `docs/decisions/2026-09-05-koog-both-platforms.md` is superseded by it. The gate that keeps it
  out is `shared/src/jvmTest/.../arch/KoogRemovalGateTest.kt` — it fails if `ai.koog` appears in any
  Kotlin file or `libs.koog.` in any Gradle file.

## Key files

| File | Purpose |
|---|---|
| `shared/src/jvmAndroidMain/.../core/adk/AdkTextGen.kt` | The agent: the run, the bound, the events |
| `shared/src/jvmAndroidMain/.../core/adk/AdkEventBridge.kt` | ADK's events → the app's `AgentEvent`s |
| `shared/src/jvmAndroidMain/.../core/adk/AdkToolBridge.kt` | An `AppTool` seen by ADK as a tool |
| `shared/src/jvmAndroidMain/.../core/adk/AdkProvider.kt` | The endpoint, the model and the key |
| `shared/src/jvmAndroidMain/.../core/adk/AdkCompletionPort.kt` | `CompletionPort` over ADK |
| `shared/src/jvmAndroidMain/.../core/adk/AdkFailure.kt` | The transport's failure, in the app's terms |
| `shared/src/commonMain/.../core/llm/contract/CompletionPort.kt` | How the model is asked a question |
| `shared/src/commonMain/.../core/ai/AppTool.kt` | What the model may do |
| `shared/src/commonMain/.../core/ai/AiToolFilters.kt` | The tool kill switch |
| `shared/src/commonMain/.../core/llm/ModelResolver.kt` | Which model |
| `shared/src/commonMain/.../feature/ai/prompts/Prompts.kt` | Every prompt string |
