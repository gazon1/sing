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

**The retries.** ADK's OpenAI-compatible transport retries on its own, and it does
it silently: the model asked the endpoint, the endpoint was busy, the transport
waited and asked again - and the reader watched a spinner that said nothing for
as long as it took. The transport's internals are not public, so the attempt
cannot be counted from inside it; but ADK's `Model` interface is public, and a
model of the app's own can wrap another model and count the attempts.

## Idea

1. Leave the catalogue on the old client and the retries inside the transport: two
   transports, one silent retry.
2. Move the catalogue next to the runtime, over the app's own HTTP client, and
   count the retries in a model decorator, so that the chat can say what is
   happening.

## Decision

Option 2. **One endpoint, one transport for the questions, and a retry the reader
can see.**

**The catalogue.** `AdkModelCatalog` asks `GET {baseUrl}/models` with the bearer
key of the profile, over the HTTP client the app already has, and reads the
identifiers out of the OpenAI-shaped answer (`data[].id`, or `models[].id`). It
sits in `core/adk`, next to the runtime, and it answers the same endpoint the
agent answers - the endpoint of the profile, with the key of the profile. The old
`OpenAiModelCatalog` and the `openai-client` dependency are gone.

**The retries.** `AdkRetryingModel` is a `Model` that wraps ADK's model. It
retries what is worth retrying - a busy endpoint (429), a failed endpoint (5xx)
and a request that did not arrive at all - up to five times, with a growing wait
between the attempts, and it reports every attempt to the app as an
`AgentEvent.Retry`. The chat shows one line: `retry 1/5`. A request the endpoint
refused - a wrong key, a wrong request - is not retried at all.

The retry is of the *model call*, never of the turn: a model call has no side
effects, while a turn may have called tools that changed the user's data.

## Rationale

A provider is reached over one transport. The catalogue was the second door into
the same endpoint, and a second door is a second place where the key, the timeout
and the errors are handled - and a second dependency that has to be kept alive.
Asking the same endpoint over the client the app already has removes the door
without removing the question.

The retry is worth saying out loud. A retry is not a failure and not a silence:
the agent is still at work, and a reader who is told nothing is left watching a
spinner that may never stop. One line - `retry 1/5` - is enough to say that,
without turning the chat into a log. Counting the attempts in a decorator is the
only way to count them: the transport's own retry is internal, and the app cannot
wrap what it cannot see.

Retrying only what is worth retrying matters more than the count. A refused
request is refused again just the same, and three refusals are three times the
wait for the same answer.

## Consequences

- The `openai-client` dependency and its `OpenAiModelCatalog`, `ModelListClient`
  and `OpenAiTimeouts` are gone. The app has one HTTP client for its questions to
  a provider.
- The catalogue's failures are the app's own `LlmFailure` kinds, mapped from the
  status the endpoint answered with.
- A busy or failing endpoint produces `AgentEvent.Retry` events, and the chat shows
  `retry N/5` while the turn runs. The notice is cleared when the turn ends.
- ADK's own retry inside the transport is still there for the failures it can
  retry; the app's decorator counts what it sees. The two do not add up to a
  single number the user can rely on, and the notice says what the app counted.
- The retry limit is the app's: five retries, with a wait that grows from half a
  second to eight seconds.

## Links

- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkModelCatalog.kt`
- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkRetryingModel.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/AgentEvent.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/ChatScreen.kt`
- `docs/decisions/2026-12-18-the-agent-runtime-is-google-adk.md`
