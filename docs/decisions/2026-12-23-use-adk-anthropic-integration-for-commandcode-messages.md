---
title: 'Use the maintained ADK Anthropic integration for CommandCode Messages models'
date: 2026-12-23
status: accepted
tags: [ai, adk, llm, providers, commandcode]
issue: '#3788'
---

# Use the maintained ADK Anthropic integration for CommandCode Messages models

## Context

Sing pins Google ADK Kotlin 2.1.0 and uses `google-adk-kotlin-integrations-openai` for Chat Completions. CommandCode exposes several protocol routes under one Provider API base:

- `POST /provider/v1/chat/completions` — OpenAI Chat Completions.
- `POST /provider/v1/responses` — OpenAI Responses.
- `POST /provider/v1/messages` — Anthropic Messages.
- `GET /provider/v1/models` — model catalogue, including `supported_endpoints`.

The current `AdkModelCatalog` reads `supported_endpoints` only to exclude models that do not advertise `/chat/completions`, then discards the metadata. `AdkProvider` always constructs ADK's `ChatCompletions` model. Messages-only models therefore cannot be selected or called.

## Provider facts

The current official CommandCode Provider API documentation says:

- Claude models are Messages-only.
- GLM-5.3 Flash, Kimi K3 and DeepSeek V4.1 Flash are also available through Messages.
- Other OpenAI/open models use Chat Completions; most also expose Responses.
- The live models endpoint reports `supported_endpoints` per model. The selected endpoint must be derived from that metadata; a request to the wrong route returns 400.
- Streaming is supported. Terminal streaming usage is emitted as `message_delta` usage on Messages.
- The Messages API uses Anthropic request/response and SSE shapes, not Chat Completions shapes.

No authenticated request was made with a user CommandCode API key, so the account's entitlements and its live per-model catalogue were not independently probed. The documented route/model matrix is verified; account-specific access remains an implementation-time check.

Do not infer Messages support from a model ID prefix or a hand-maintained list. Catalogue metadata is the contract.

## Exact maintained ADK support (pinned 2.1.0)

The pinned upstream tag `google/adk-kotlin:v2.1.0` contains and publishes:

`com.google.adk:google-adk-kotlin-integrations-anthropic:2.1.0`

Its `Claude` model accepts an injected official Anthropic SDK `AnthropicClient`:

`Claude(name, client)`

The integration's own JVM tests build an `AnthropicOkHttpClient` with a custom `baseUrl`, API key and retry policy, then pass that client to `Claude`. They verify the `/v1/messages` request, tool declaration conversion, tool-use / tool-result history, response and usage conversion, and streaming accumulation. The class accepts the selected model name as a string; it does not require the model ID to be a compile-time Claude enum.

For CommandCode, configure the Anthropic SDK base URL as:

`https://api.commandcode.ai/provider`

The SDK appends `/v1/messages`, producing the required full path `https://api.commandcode.ai/provider/v1/messages`. Do not set the base URL to `.../provider/v1`, which would duplicate the version segment.

The SDK supports API-key authentication and custom headers. CommandCode accepts the Anthropic SDK's `x-api-key` header as well as bearer auth. A per-conversation `CommandCode-Session-Id` header is mandatory (see below).

## Android and JVM implications

The ADK Anthropic integration's upstream `integrations/anthropic/build.gradle.kts` applies `kotlin("jvm")`, not `kotlin("multiplatform")`. The source is under `src/jvmMain`; the module comment explicitly describes it as JVM-only because the Anthropic Java SDK has no Android or multiplatform variant.

The artifact is maintained and usable on JVM Desktop. The upstream publication does not provide an Android-specific Anthropic integration variant. It is not valid to claim Android compatibility from the JVM source or from the fact that the app's existing ADK core/OpenAI artifacts have Android variants.

Therefore the decision is **GO for the maintained ADK integration as the only acceptable Messages implementation, with Android compatibility as a hard implementation gate**. The integration issue must first prove dependency resolution, compilation and runtime behavior on both Android (minimum supported API) and JVM Desktop. If Android cannot consume the module safely, stop and record NO-GO; do not add a custom `Model`, custom HTTP/SSE transport, second runtime or platform-only provider behavior.

## Request, response and runtime semantics

| Concern | Chat Completions (current) | Anthropic Messages (candidate) |
|---|---|---|
| Request | OpenAI `messages`, `tools`, `tool_calls` | Anthropic `system`, `messages`, `tools`, `input_schema`, `tool_use` |
| Tool result | OpenAI tool message with call ID | User message containing `tool_result` with matching `tool_use_id` |
| Streaming | Chat Completions delta chunks, finish chunk and usage chunk | Anthropic message/content-block start/delta/stop, message delta and message stop |
| Usage | OpenAI usage metadata | Anthropic input/output usage, terminal `message_delta` |
| Errors | OpenAI error envelope | Anthropic `type: error` envelope and typed SDK exceptions |
| Cancellation | Existing ADK Ktor streaming path | ADK integration closes the SDK stream when collection is cancelled; the upstream source explicitly notes that cancellation of a non-streaming future does not cancel its underlying HTTP request |
| Retries | ADK Chat Completions transport owns two retries and exposes per-attempt headers for the app's retry notice | Anthropic Java SDK defaults to two retries for connection/timeouts, 408, 409, 429 and 5xx; its client can set `maxRetries`. The SDK's public `Interceptor` is applied to every request including retries, so it can expose actual attempts. Do not add a second retry loop. |

Sing uses streaming for chat turns, so the streaming cancellation path is the relevant normal path. Unary cancellation behavior must nevertheless be documented and tested if a non-streaming caller is introduced.

## CommandCode session affinity is required now

The current official provider documentation states that every Chat Completions, Responses and Messages request requires a stable `CommandCode-Session-Id` per conversation. Since 2026-12-23 00:00 UTC, GOAT/Pro/Max requests without it fail with HTTP 400 `session_id_required`.

The current `AdkProvider.model` adds only Authorization and does not send this header. This means the existing CommandCode Chat Completions path is also missing a newly mandatory request header. Track that compatibility fix separately in [#3905](https://github.com/gazon1/sing/issues/3905); the Messages implementation must use the same stable app conversation ID.

## Decision and implementation boundary

1. Keep ADK as the only runtime and use its maintained Anthropic integration. No custom HTTP/SSE client or custom ADK `Model`.
2. Extend the app-owned catalogue result to retain model ID plus `supported_endpoints`. The settings UI can still render IDs, but runtime route selection must use the capability metadata.
3. Prefer Chat Completions whenever the selected model advertises `/chat/completions`; use Messages only when it advertises `/messages` and does not advertise Chat Completions. Missing or malformed metadata for CommandCode fails closed.
4. Build the Anthropic SDK client from the active profile's key, not environment credentials. Configure the CommandCode base URL exactly as above and attach the stable session header.
5. Keep the current runner, tools, round bounds, transcript, usage accounting, `TextGenPort` and `AgentEvent` contracts.
6. Explicitly configure the Anthropic SDK retry budget. Use its public `Interceptor` (applied to retries too) to count actual attempts and bridge retry notices; do not add an outer retry loop or fabricate retry events.
7. Prove Android compatibility before adding the dependency to a source set shared by Android and Desktop.

The bounded implementation task is tracked in [#3906](https://github.com/gazon1/sing/issues/3906). The current research change does not alter runtime code or dependencies.

## Consequences

- Messages-only CommandCode models become implementable through the maintained ADK model integration; no protocol implementation is owned by Sing.
- No model-name heuristic or parallel provider registry is introduced.
- Android compatibility remains an explicit unverified gate until #3906 runs the Android build and runtime smoke test.
- Account-specific model entitlements remain to be checked against the authenticated live catalogue during implementation.
- The required CommandCode session-affinity header is tracked separately in #3905.
- No dependencies or production routing change in this ADR-only change.

## Upstream evidence

- ADK Kotlin 2.1.0 source: `integrations/anthropic/build.gradle.kts`, `integrations/anthropic/src/jvmMain/kotlin/com/google/adk/kt/models/anthropic/Claude.kt`, and `integrations/anthropic/src/jvmTest/kotlin/com/google/adk/kt/models/anthropic/ClaudeTest.kt`.
- Anthropic Java SDK 2.65.0: `AnthropicOkHttpClient.Builder.baseUrl`, `apiKey`, `putHeader`, `maxRetries`, and `addInterceptor`; `ClientOptions` documents that interceptors wrap every request, including retries.
- Official CommandCode Provider API: https://commandcode.ai/docs/provider

## Links

- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkProvider.kt`
- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkModelCatalog.kt`
- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkTextGen.kt`
- `docs/decisions/2026-12-18-the-agent-runtime-is-google-adk.md`
- `docs/decisions/2026-12-18-the-model-catalogue-and-the-retries-live-next-to-the-runtime.md`
