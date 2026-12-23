---
title: 'Keep ADK sessionLoadConfig disabled until Sing proves a safe context policy'
date: 2026-12-23
status: proposed
tags: [ai, adk, sessions, context]
issue: '#3902'
---

# Keep ADK sessionLoadConfig disabled until Sing proves a safe context policy

## Updated context

Sing has upgraded to Google ADK Kotlin 2.2.0 in merged PR #3891. The earlier objection that the API was unavailable on the pinned dependency is obsolete.

The current implementation remains unchanged:

- `AdkTextGen.runTurn` creates `RunConfig` with SSE and `maxLlmCalls`, but leaves `sessionLoadConfig` null.
- `AdkSessionService.getSession(key, config)` ignores `config` and returns the canonical mutable `Session`.
- The canonical ADK event history is retained in the process. Room stores a separate text transcript and cannot reconstruct live tool-call / function-response events after a process restart.

## Verified ADK Kotlin 2.2.0 contract

The exact upstream 2.2.0 implementation and tests establish:

- `RunConfig.sessionLoadConfig: GetSessionConfig?` is passed by `AbstractRunner.getOrCreateSession` to `SessionService.getSession`.
- `GetSessionConfig` supports `numRecentEvents` and `afterTimestamp`; when both are set, both filters apply. A negative `numRecentEvents` is rejected; zero deliberately returns an empty event list.
- `InMemorySessionService.getSession` creates a detached session copy containing the selected events. `Session.detachedCopy` copies the state and event list but shares the individual `Event` objects; it does not truncate the canonical stored session. Code must not mutate previously stored event objects through a filtered view.
- Events produced during the run are appended through `SessionService.appendEvent`. A custom service that returns a detached view must therefore persist each final event to the canonical session as well as update the run's view. Returning a filtered copy without implementing that lifecycle would lose new history.
- ADK documents that the selected window must contain the whole in-progress invocation, the latest compaction event and any active rewind target. Compaction and `Context.addSessionToMemory` see only the loaded events. A non-null config bypasses `BufferedSessionService`'s read cache.

This is an event selection boundary, not a token budget, summarizer, relevance selector or retained-memory limit. Event sizes vary substantially.

## Current Sing-specific conclusion

**NO-GO for enabling a fixed recent-event limit in production today. GO for a bounded implementation experiment and correctness/measurement work.**

The dependency upgrade removes the API-availability blocker and upstream provides a working detached-copy pattern. It does not establish a safe value for Sing.

A detached view can bound the history exposed to the model, but the canonical event list remains in memory. It therefore does not reduce retained session memory. It adds a per-run event-list copy and can reduce prompt size / model latency, but may discard older user corrections and relevant tool results. Sing currently does not configure ADK event compaction in its `InMemoryRunner`, so there is no established summary event that preserves older conversational facts.

A static event count also cannot guarantee a whole invocation: one turn can produce multiple tool calls and results, and the app's four tool-round limit does not bound the number or byte size of tool events within a round. The implementation must not silently split a tool-call / function-response relationship.

## Replanned work

### 1. Implement a correct detached load view in Sing's custom service

Change `AdkSessionService` so that:

- `getSession(key, null)` preserves current identity behavior unless tests prove a safe compatible alternative is needed.
- `getSession(key, config)` returns a detached `Session` with a filtered event list and an independent mutable state container. ADK's `Session.detachedCopy` shares the individual `Event` instances, so the service must treat existing events as immutable; it must not mutate the canonical event list, canonical state or last-update timestamp.
- Override `appendEvent` for detached views. Preserve ADK's lifecycle exactly: partial events are ignored; `temp:` state is visible to the current invocation but is removed from the event before canonical persistence; non-temp state deltas are applied once per state container; the final event is appended once to the canonical full history and once to the current run view; timestamps and ordering remain consistent. Do not mutate any already-stored Event object.
- Serialize canonical append/state updates under the service mutex. Do not append the same event twice or lose it when a run fails/cancels after earlier events have been persisted.
- Keep ownership/deletion checks and existing seed-once behavior intact.
- Do not change the Room transcript schema or make it pretend to contain ADK tool events.

### 2. Add service-level contract tests

Cover:

- Null config retains the existing full-history behavior.
- `numRecentEvents` and `afterTimestamp`, including their composition and zero.
- A filtered read is detached: mutating its events/state does not mutate the canonical session.
- Events appended during a filtered run are visible in that run and are retained exactly once in the canonical full history; the next unfiltered read sees the full ordered history.
- State deltas, `temp:` keys, `State.REMOVED`, partial events and `lastUpdateTime` follow ADK's append contract.
- Two sequential filtered turns do not lose events from the first turn.
- Concurrent appends are serialized and do not overwrite canonical history.
- Deleting a conversation while a filtered view exists cannot resurrect its session.

### 3. Add runner-level semantic tests using a recording model

Use the real ADK 2.2.0 `InMemoryRunner` and a deterministic `DummyModel`/recording model; do not use a live provider.

Prove:

- The model receives only the configured loaded events plus the current user message.
- The canonical store retains all prior events after the filtered run.
- A tool call and its matching function response are never split by the production candidate window. Include multi-tool and multi-round turns.
- An earlier user correction is either still present in model-visible context or the policy explicitly declares that it is not guaranteed. A passing recent-N fixture must not be presented as proof that arbitrary old corrections survive.
- The whole current invocation, compaction event and active rewind target are included whenever those ADK features are used. If Sing does not enable compaction/rewind, document that fact and keep their compatibility tests at the adapter boundary.
- A failure or cancellation does not fabricate a completed turn and does not drop already appended canonical events.

### 4. Measure the actual trade-off before selecting a bound

Compare full history with candidate windows (for example 32 / 64 / 128 events; candidates only, not a preselected production value) on reproducible short, medium and long synthetic conversations containing variable-size text and tool payloads.

Record separately:

- number of events loaded;
- serialized/model-input bytes or token estimate seen by the recording model;
- `getSession` latency and allocation/copy cost;
- end-to-end local runner overhead with a deterministic model;
- retained canonical event count and memory, which should remain unchanged.

Do not claim memory savings. Do not use a synthetic benchmark as evidence of model answer quality. Add explicit correction and tool-pair counterexamples to the report.

### 5. Make a separate rollout decision

Keep `RunConfig.sessionLoadConfig = null` in production until steps 1–4 are complete and the measured context-size/latency benefit justifies the correctness trade-off.

If no event-count candidate can preserve the required semantics, close the implementation path as NO-GO and keep full history. A future solution would need an explicit memory/compaction strategy that preserves corrections and tool semantics; do not invent a magic event count.

## Acceptance criteria

- [x] ADK Kotlin 2.2.0 is merged in #3891 and the exact public API / runner call path is verified.
- [ ] Sing's custom service implements detached filtered views with a correct canonical append lifecycle.
- [ ] Service-level tests prove filtered-view isolation, append/state semantics and canonical history retention.
- [ ] Runner-level tests prove model-visible selection, tool-call/result integrity and correction behavior.
- [ ] Candidate windows are measured on variable-size representative fixtures; retained memory is reported separately.
- [ ] A production GO/NO-GO decision and any justified bound are recorded.
- [x] No production truncation is enabled before the above evidence exists.

## Sources inspected

- ADK Kotlin 2.2.0: `RunConfig.kt`, `AbstractRunner.kt`, `GetSessionConfig.kt`, `SessionService.kt`, `InMemorySessionService.kt`, `InMemoryRunnerTest.kt`, `InMemorySessionServiceTest.kt`.
- Sing: `AdkSessionService.kt`, `AdkSessionServiceTest.kt`, `AdkTextGen.kt`, `AdkRuntimeTest.kt`.
- Upgrade: [PR #3891](https://github.com/gazon1/sing/pull/3891).

## Consequences

- ADK 2.2.0 is already the project dependency; this issue does not request another upgrade.
- The current production behavior remains full ADK event history.
- The first implementation milestone is a correct filtered-view adapter, not enabling a bound.
- No Room migration or transcript rewrite is in scope.
- Android and JVM Desktop must both compile and pass the relevant tests. No iOS work is in scope.
