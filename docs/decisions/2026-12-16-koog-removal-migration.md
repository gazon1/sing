---
title: Koog removal migration (#3563)
date: 2026-12-16
status: accepted
tags: [ai, koog, kmp, mcp]
issue: '#3563'
supersedes: [2026-09-05-koog-both-platforms]
---

# Koog removal migration

## Context

The model/tool/MCP stack was built on JetBrains Koog. Koog supplied the message and
tool types, the agent loop's inputs, the tool implementations' base class, the model
identity, the prompt executor and the JSON serializer that the MCP schema adapter
spoke. Every one of those was a framework type in the application's own contracts,
which meant:

- a tool's arguments travelled model → Koog JSON → kotlinx JSON → the tool;
- the MCP server needed a Koog→MCP adapter for both the schema and the arguments;
- the model transport was Koog's OkHttp client on one side and a separate Ktor
  implementation of the same provider on the other;
- the project's tool catalogue, its write classification and the loop's semantics were
  only legible to somebody who knew Koog.

The repository already pinned `com.aallam.openai:openai-client:4.2.0` in `commonMain`,
next to Ktor and kotlinx.serialization. The transport Koog provided was therefore
replaceable with something already in the dependency graph — and the contracts around
it did not have to be a framework's at all.

## Idea

1. Keep Koog and contain it: the framework types stay, but only inside one package.
2. Replace Koog's contracts with app-owned ones and keep the framework as an
   implementation detail behind them.
3. Remove Koog: the app owns the model contract, the tool contract, the loop and the
   transport, and Koog is not in the dependency graph at all.

## Decision

Option 3. Koog is gone from the dependency graph, from the production sources, from the
tests and from the documentation.

What replaced it:

- **Model contract** — `core/llm/contract`: `ChatMessage`, `ToolCall`, `ToolDefinition`,
  `ModelId`, `ModelStreamFrame`, and the `CompletionPort` that both the complete and
  the streaming paths go through.
- **Tool contract** — `core/ai/AppTool` (name, description, JSON-Schema definition,
  `execute(JsonElement)`) with `core/ai/JsonTool<I>` as the serializer-backed base.
  The JSON Schema of a tool's arguments is derived from the same serializer that
  decodes them (`core/ai/JsonSchema`), so the schema the model reads and the
  arguments the tool accepts cannot drift apart.
- **Transport** — `core/llm/OpenAiCompletionPort`, over the already-pinned OpenAI Kotlin
  client. No new runtime dependency.
- **Loop** — `core/ai/ToolCallLoop`, app-owned and recognisable as the same loop it was:
  the rounds, the call-id matching, the failure isolation, the round cap and the final
  no-tools round are unchanged.
- **MCP** — `mcp/ToolRegistrar` takes `List<AppTool>` and builds the MCP schema from the
  tool's own definition (`mcp/schema/AppToolSchema`). There is no Koog serialization
  adapter left in the path.

Delivery order was #3564 (inventory and characterization) → #3565 (contracts) → #3566
(transport) → #3567 (tools) → #3568 (MCP) → #3569 (dependency, documentation and the
gate).

## Rationale

The application had two contracts for the same thing — the catalogue's tool entry and
the tool class — and Koog's types sat between them. Every question about the tool
surface (which tools exist, what a tool's arguments are, whether a tool is allowed to
write) had to be answered by looking at a framework type rather than at the
application's own declaration. That is the cost the framework charged, and it was paid
on every surface: the in-app loop, the MCP server, the DI graph and the tests.

Owning the contracts costs one thing: the JSON Schema generator. Koog derived a tool's
schema from its descriptor; nothing in the project did. `core/ai/JsonSchema` derives it
from the serializer instead, which is a smaller source of truth than a descriptor: the
serializer is what decodes the arguments, so the schema cannot describe arguments the
tool would reject. The supported subset is written down and unsupported constructs
raise rather than degrade silently — a schema that pretends to accept what the tool
cannot decode is worse than no schema.

The transport was the one place where a replacement could have meant a new dependency,
and it did not: the OpenAI Kotlin client was already in the graph, already multiplatform,
and already spoke the provider the settings configure. Reusing it removed Koog's OkHttp
client instead of adding a second HTTP stack beside it.

The catalogue did not change. `McpToolCatalog` stays the single source of truth for
names, descriptions, annotations and write classification, and the DI list stays the
single source of truth for what is wired. Neither was duplicated: `AppTool` replaced
Koog's `Tool` in the same position, not beside it.

## Consequences

- The framework is gone from `gradle/libs.versions.toml`, from `:shared`, from
  `:mcp-server` and from the desktop test classpath.
- `KoogAgentService` is `AiAgentService`; `KoogPromptExecutorPort`, `PromptExecutorPort`,
  `KoogPromptExecutorFactory`, `JvmKoogFactory`, `AndroidPromptExecutorPort`,
  `KoogToolCallLoop`, `KoogJsonSchemaBuilder` and `KoogJsonElementAdapter` are deleted.
- `KoogCompletionPort` was a bridge, not a destination: it is deleted too, and
  `CompletionPort` is the only model seam.
- The transport models no usage. `CompletionPort` carries the messages, the model
  and the tool definitions, and nothing else: there is no usage field to fill in,
  so none was invented. The app's token accounting keeps the approximation ADR
  `2026-10-02-usage-recording-textgen-architecture.md` describes, and an absent
  provider number is not turned into a zero. The contract type that would have
  carried it — `TokenUsage` — is gone rather than left behind empty.
- The tool call id the transport reports is the provider's id, not the id object
  rendered as a string. The loop joins a tool's result to the call that asked for
  it by that id, so an id that does not survive the trip is a result nobody can
  place.
- `KoogRemovalGateTest` fails on a Kotlin reference to the `ai.koog` package anywhere
  in the repository and on a Gradle file that names the dependency — with a positive
  control, because a scan that cannot fail is not a gate.
- Historical ADRs stay readable and are marked superseded rather than rewritten.
- The skills that described Koog are removed or rewritten against the app-owned
  contracts.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/contract/`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ai/AppTool.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ai/JsonSchema.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ai/ToolCallLoop.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/OpenAiCompletionPort.kt`
- `shared/src/jvmMain/kotlin/com/singularity/todo/mcp/ToolRegistrar.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/KoogRemovalGateTest.kt`
- `docs/plans/2026-12-16-koog-removal-inventory-3564-3569.md`
