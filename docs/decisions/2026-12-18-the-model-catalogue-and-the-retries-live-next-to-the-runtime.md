---
title: 'The model catalogue and the visible retries live next to the agent runtime'
date: 2026-12-18
status: accepted
tags: [ai, adk, llm, providers]
issue: '#3777, #3778'
---

# The model catalogue and the visible retries live next to the agent runtime

## Context

Two things around the agent runtime were still speaking to the provider their own
way, while the agent itself spoke to it through ADK.

**The model catalogue.** The settings screen asks the endpoint what it can answer
with. That question went to the old OpenAI client (`com.aallam.openai`), which
brought its own transport, its own exceptions and its own lifecycle - a second
client to close, a second set of errors to map, and a second dependency in the
graph. The endpoint was therefore reachable in two ways, one of them older than
the agent.

**The retries.** ADK 2.1.0's OpenAI-compatible transport owns two retries per
model call. The initial application decorator also retried the model, which
could multiply HTTP attempts and restart a partially delivered stream. The
public `HttpOptions` has no retry configuration. The public
`ChatCompletions.withHeadersProvider` callback runs before each HTTP attempt
and allows the app to report the actual retry.

## Idea

1. Leave the catalogue on the old client and the retries inside the transport: two
   transports, one silent retry.
2. Move the catalogue next to the runtime, over the app's own HTTP client, and
   observe transport attempts in a model decorator, so that the chat can say what is
   happening.

## Decision

Option 2. **One endpoint, one transport for the questions, and a retry the reader
can see.**

**The catalogue.** `AdkModelCatalog` asks `GET {baseUrl}/models` with the bearer
key of the profile, over the HTTP client the app already has, and reads the
identifiers out of the OpenAI-shaped answer (`data` or `models`, with `id` or
`name`). Malformed entries are skipped. It
sits in `core/adk`, next to the runtime, and it answers the same endpoint the
agent answers - the endpoint of the profile, with the key of the profile. The old
`OpenAiModelCatalog` and the `openai-client` dependency are gone.

**The retries.** `AdkRetryingModel` counts the attempts via the per-attempt
header callback. ADK alone decides when to retry and owns the backoff. The
budget is two retries after the initial attempt per model call. Each actual
retry emits `AgentEvent.Retry` and the chat shows `retry N/2`. An interrupted
stream fails once it has delivered any SSE data. No outer retry repeats it.

ADK retries 429, 5xx, connection failures, 408 and 409. Ordinary 400, 401, 403
and other permanent status responses fail immediately. Its response header
`x-should-retry` can override the status policy. The pinned public API exposes
neither that response header nor a way to disable transport retries. Strict
application-controlled status rules require a separately agreed ADK change
([#3791](https://github.com/gazon1/sing/issues/3791)).
The transport's retry budget applies to the individual model call. Tool
execution and the agent's five logical model calls retain their own bound.

The catalogue uses `supported_endpoints` when provided by the endpoint:
models that explicitly advertise routes without `/chat/completions` are
excluded. Catalogues without that metadata remain supported. CommandCode's
live catalogue includes models available exclusively through `/messages`.
The [provider API documentation](https://commandcode.ai/docs/provider#models)
describes this metadata.

## Rationale

The existing ADK transport handles questions and the app's existing HTTP
client reads the catalogue. A per-attempt callback provides visibility into
the existing retry mechanism and avoids replaying the model after streaming
has started. The request configuration and bearer key are captured once
for the turn, including retries. The selected catalogue model id is retained;
the built-in OpenAI list does not restrict identifiers offered by the endpoint.

## Consequences

- The old `openai-client` dependency remains removed.
- The retry notice represents a transport attempt after backoff and is cleared
  when the turn ends.
- The transport budget is verified by HTTP tests against 429 and 5xx
  sequences, ordinary permanent errors, and a broken partial SSE response.
- Cancellation propagates and provider failure prevents `TurnCompleted`.
- The model picker excludes CommandCode models advertised as incompatible
  with Chat Completions. Anthropic Messages remains an open question (#3788).

## Links

- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkModelCatalog.kt`
- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkRetryingModel.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/AgentEvent.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/ChatScreen.kt`
- `docs/decisions/2026-12-18-the-agent-runtime-is-google-adk.md`
