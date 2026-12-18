---
name: singularity-todo-ai-agent
description: 'App-owned AI agent architecture for the Singularity Todo KMP app. Use when building or changing the in-app agent: the CompletionPort contract, the ModelResolver, the ToolCallLoop that runs tool rounds, the AiAgentService that wires them, kill switches, or the OpenAI-compatible transport. Covers why no agent framework is in the tree and what replaces it.'
---

# AI Agent — the app-owned agent

The app has no agent framework. There is no Koog, no agent runtime, no prompt DSL: the agent is
four app-owned pieces and the loop that ties them together. This skill says what they are and
where each one lives.

## The four pieces

```
TextGenPort (interface, feature/ai)
    └── AiAgentService ── wraps CompletionPort + ModelResolver + tools
    └── UsageRecordingTextGen ── wraps a delegate, records token usage
    └── FakeTextGen ── in-memory placeholder (tests)

CompletionPort (core/llm/contract) ── how the model is asked
ModelResolver (core/llm) ── which model is asked
ToolCallLoop (core/ai) ── the rounds in which the model may call tools
AppTool (core/ai) ── what the model may do
```

Nothing above names a vendor. A vendor name appears only in the transport
(`core/llm/OpenAiCompletionPort.kt`), behind `CompletionPort`.

## The contracts — `core/llm/contract/`

| Type | What it is |
|---|---|
| `ChatMessage` | `System`, `User`, `Assistant` (text + tool calls), `ToolResult` |
| `ToolCall` | `id`, `name`, `arguments` (a `JsonElement`) |
| `ToolDefinition` | `name`, `description`, `parametersJsonSchema` — what the model request carries |
| `ModelId` | `provider` + `model` — both plain strings, no vendor enum |
| `ModelStreamFrame` | `TextDelta` or `ToolCallComplete` |
| `ToolExecutionResult` | `callId`, `toolName`, `content`, `isError` |
| `CompletionPort` | `complete(messages, model, tools)` and `stream(messages, model, tools)` |

`CompletionPort.complete` answers a whole round at once; `CompletionPort.stream` answers it in
pieces. The chat screen reads the stream; a tool that asks the model a question reads the whole
answer.

## The loop — `core/ai/ToolCallLoop.kt`

One chat turn, in app terms:

1. the messages go to the model, with the tools' definitions offered;
2. if the model answered without calling a tool, the turn is over;
3. if it called tools, they run, their results go back as `ToolResult` messages, and the model is
   asked again;
4. after `ToolCallLoop.DEFAULT_MAX_ROUNDS` (4) the model is asked once more with **no** tools and
   the turn ends.

The loop is `internal` to `core/ai` and emits `AgentEvent`s: `TextDelta`, `ToolCallUpdated`,
`TurnCompleted`. It never throws a tool's failure into the turn: a tool that fails produces a
`ToolExecutionResult` with `isError = true`, and the model sees the failure as text.

## The agent — `feature/ai/AiAgentService.kt`

`AiAgentService` implements `TextGenPort` and is what `TextGenPort` resolves to in DI (wrapped by
`UsageRecordingTextGen`). It holds:

- the `CompletionPort` — how the model is asked;
- the `ModelResolver` — which model is asked;
- the `ModelCatalogPort` — the list of models the endpoint offers;
- the tools, as `List<AppTool>`, filtered by the remote config's tool flags;
- the `ProfileAwareSecureStorage` — the API key.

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

## The model — `core/llm/`

| What | Where |
|---|---|
| The model the settings ask for | `ModelResolver` / `SettingsModelResolver` |
| A known model id → `ModelId` | `core/llm/KnownModels.kt` (`resolveModel(id)`) |
| A model id through remote flags | `resolveModelWithFlags(id, flags)` |
| The endpoint's model list | `ModelCatalogPort` / `OpenAiModelCatalog` |
| The transport | `OpenAiCompletionPort` — the only place a vendor name appears |
| A request that failed | `LlmFailure` (kind + status; never the key or the request body) |

`ModelResolver.resolve()` is `suspend` and resolved **per call**, not once at construction: the
model the user picked in the settings changes while the app runs.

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
single<CompletionPort> { OpenAiCompletionPort(get(), get()) }
single<ModelResolver> { SettingsModelResolver(get(), get()) }
single<ModelCatalogPort> { OpenAiModelCatalog() }
single<List<AppTool>> { listOf(get<RefineTaskTool>(), /* … */) }
single<TextGenPort> { UsageRecordingTextGen(AiAgentService(/* … */), get(), get(), get()) }
```

`AiToolsModule.{jvm,android}.kt` hold these. The tool list is an explicit `listOf(…)` in the DI
module, not a `getAll()`: the tools are `AppTool`s with a common supertype, and an explicit list
keeps the offer to the model visible in one place. See `singularity-todo-ai-tool`.

## Testing

- `FakeCompletionPort` (`shared/src/commonTest/.../feature/ai/tools/FakeCompletionPort.kt`) — a
  `CompletionPort` that records the messages it was given and answers with a canned text;
- `FakeTextGen` (`shared/src/test/fakes/`) — a `TextGenPort` placeholder;
- the loop is tested in `shared/src/jvmTest/.../core/ai/ToolCallLoopTest.kt`.

No test needs a network, an API key, or a provider.

## What this replaces

The framework that used to sit here (Koog) is gone: the ADR is
`docs/decisions/2026-12-16-koog-removal-migration.md`, the earlier decision
`docs/decisions/2026-09-05-koog-both-platforms.md` is superseded by it. The gate that keeps it
out is `shared/src/jvmTest/.../arch/KoogRemovalGateTest.kt` — it fails if `ai.koog` appears in any
Kotlin file or `libs.koog.` in any Gradle file.

## Key files

| File | Purpose |
|---|---|
| `shared/src/commonMain/.../core/llm/contract/CompletionPort.kt` | How the model is asked |
| `shared/src/commonMain/.../core/llm/contract/` | The message, tool-call and model types |
| `shared/src/commonMain/.../core/ai/ToolCallLoop.kt` | The tool rounds |
| `shared/src/commonMain/.../core/ai/AppTool.kt` | What the model may do |
| `shared/src/commonMain/.../core/ai/AiToolFilters.kt` | The tool kill switch |
| `shared/src/commonMain/.../core/llm/OpenAiCompletionPort.kt` | The transport |
| `shared/src/commonMain/.../core/llm/ModelResolver.kt` | Which model |
| `shared/src/commonMain/.../feature/ai/AiAgentService.kt` | The agent |
| `shared/src/commonMain/.../feature/ai/prompts/Prompts.kt` | Every prompt string |
