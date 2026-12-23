---
title: 'Do not enable ADK sessionLoadConfig for the in-memory chat session'
date: 2026-12-23
status: accepted
tags: [ai, adk, sessions, context]
issue: '#3902'
---

# Do not enable ADK sessionLoadConfig for the in-memory chat session

## Context

Sing pins Google ADK Kotlin 2.1.0. The `sessionLoadConfig` property is introduced in ADK Kotlin 2.2.0, so using it would first require an ADK upgrade.

Sing's `AdkSessionService` is not ADK's `InMemorySessionService`. It owns one mutable `Session` object per conversation, returns that same object from `getSession`, and keeps the complete ADK event list in the process. The Room transcript is a separate text representation; it does not contain the ADK tool-call / function-response event history.

## Exact API and semantics (ADK Kotlin 2.2.0)

The public API is:

- `RunConfig.sessionLoadConfig: GetSessionConfig?`
- `GetSessionConfig(numRecentEvents: Int? = null, afterTimestamp: Instant? = null)`
- `numRecentEvents` keeps the last N events; zero returns no events.
- `afterTimestamp` keeps events at or after the timestamp. If both filters are set, both apply.
- A null `sessionLoadConfig` loads all events.

`AbstractRunner.runAsync` passes `runConfig?.sessionLoadConfig` to `SessionService.getSession`. The filtering is therefore a SessionService load-view contract, not an event deletion or compaction operation. ADK's 2.2.0 `InMemorySessionService` implements it by making a detached session copy with a filtered event list; the canonical stored session remains unchanged.

Important ADK 2.2.0 constraints documented on `RunConfig.sessionLoadConfig`:

- The selected window must contain the whole in-progress invocation.
- It must contain the latest compaction event.
- It must contain any active rewind target.
- Compaction and `Context.addSessionToMemory` see only the loaded events.
- A non-null load config bypasses the cache in `BufferedSessionService`.

This is an event-count/time filter. It is not a token budget, summarizer, relevance selector, or durable deletion policy. One event may contain a short user message or a very large tool payload.

## Decision

**NO-GO: do not upgrade ADK or enable a bounded load window for Sing's current in-memory session service.**

The current `AdkSessionService.getSession(key, config)` ignores `config` and returns the canonical mutable `Session`. Merely adding `RunConfig.sessionLoadConfig` would therefore have no effect.

Applying `takeLast(N)` to the canonical session would be destructive: older tool-call / function-response pairs and user corrections would disappear from the only in-process ADK event history. Returning a filtered copy is not a drop-in fix either: ADK appends subsequent events to the returned session, so a custom service would need a deliberate append/merge lifecycle that keeps the canonical full history intact. The service currently relies on shared mutable session identity.

Even a correct detached load view would not reduce the retained event history in this architecture. The complete session remains in the `sessions` map; a filtered copy adds transient allocations. It could reduce the history presented to a model, but that is a separate context-quality trade-off, not a memory-saving guarantee. No representative application benchmark has been run, and no memory/latency benefit is claimed.

The correctness risk is material. A recent-N event window can split a tool call from its result, remove an earlier user correction that remains relevant, or omit the compaction/rewind boundary ADK requires. Event count cannot express any of those semantic constraints.

Keep the existing behavior: full in-process ADK history for a live session, and Room transcript seeding only when a session is absent. Do not silently truncate or compact the ADK history.

## Evidence and verification

Inspected the exact published-source tag `google/adk-kotlin:v2.2.0`:

- `core/src/commonMain/kotlin/com/google/adk/kt/agents/RunConfig.kt`
- `core/src/commonMain/kotlin/com/google/adk/kt/runners/AbstractRunner.kt`
- `core/src/commonMain/kotlin/com/google/adk/kt/sessions/GetSessionConfig.kt`
- `core/src/commonMain/kotlin/com/google/adk/kt/sessions/SessionService.kt`
- `core/src/commonMain/kotlin/com/google/adk/kt/sessions/InMemorySessionService.kt`
- `core/src/commonTest/kotlin/com/google/adk/kt/sessions/GetSessionConfigTest.kt`
- `core/src/commonTest/kotlin/com/google/adk/kt/sessions/InMemorySessionServiceTest.kt`

Inspected Sing's pinned ADK version, `AdkSessionService`, `AdkTextGen.runTurn`, and `AdkSessionServiceTest`.

The upstream tests verify filter mechanics, not that arbitrary event-count windows preserve Sing-specific user corrections or complete tool-call/result relationships. No app-level load-window tests or representative memory/latency benchmark were run because the decision is not to enable a load window.

## Revisit conditions

Reopen only when there is a concrete context-window or latency problem that the current full-history session causes. A new proposal must:

1. Upgrade ADK deliberately and verify the exact published API.
2. Make `getSession` return a detached load view while preserving a canonical append-only event history; do not mutate or discard the canonical history.
3. Prove with app-level fixtures that user corrections, complete tool-call/function-response pairs, the in-progress invocation, compaction event and active rewind target survive the chosen boundary.
4. Include variable-size events and tool payloads; demonstrate that event count is not treated as a token budget.
5. Benchmark representative short, medium and long conversations for model-input size, load latency, allocation and retained memory. Report the trade-off rather than assuming a memory reduction.
6. Keep the feature disabled by default until behavioral proof and measured benefit justify a concrete bound.

## Consequences

- ADK remains pinned at 2.1.0 for this issue.
- `RunConfig.sessionLoadConfig` remains unset.
- No session history is truncated, no migration is needed, and no runtime behavior changes.
- The two unfulfilled research criteria (app-level semantic-boundary tests and representative measurements) remain explicit revisit requirements, not claims of completed verification.

## Links

- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkSessionService.kt`
- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkTextGen.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/adk/AdkSessionServiceTest.kt`
- `docs/decisions/2026-12-18-the-conversation-memory-is-adks-session.md`
