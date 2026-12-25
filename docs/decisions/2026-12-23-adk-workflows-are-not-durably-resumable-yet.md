---
title: "ADK workflow resume is not enabled until side effects are replay-safe"
date: 2026-12-23
status: accepted
tags: [ai, adk, workflows, persistence, reliability]
issue: "#3901"
---

# Context

Sing's `AdkSessionService` is process-local. Room owns the user-visible chat transcript, proposals and user decisions; the transcript is not an execution log and cannot reconstruct ADK tool-call/result pairs or workflow node outputs. ADK Kotlin 2.1.0 does have a resumability mechanism, but it is event-log replay, not a durable snapshot of a suspended coroutine: `Runner.runAsync` accepts an `invocationId`, `ResumabilityConfig` opts an app in, and `ResumeScan` reconstructs node outputs, routes and interrupt answers from persisted session events. The runner replays completed node results and reruns unfinished work according to node `rerunOnResume` behavior.

The persistence options in the pinned ADK line do not provide one portable drop-in for Sing: `RoomSessionService` is in ADK's `androidMain` artifact/source set, while the alternative `VertexAiSessionService` is remote JVM infrastructure. Sing ships Android and JVM Desktop, owns its local Room database, and must keep profile/account ownership and product data under app control. ADK's public `SessionService` and `SessionJson` can support an app-owned adapter, but they persist session events/state, not an atomic transaction spanning an external tool side effect and its result event.

# Decision

**NO-GO: do not add durable ADK workflow persistence, enable resumability, or use `requestInput` for product workflows now.** The current product has no approved human-paused workflow requiring process-death resume. The existing proposal UI remains the only confirmation mechanism. Keep the current in-memory ADK session behavior and Room's canonical ownership unchanged.

This is a deliberate deferral, not a claim that ADK cannot resume. ADK 2.1.0 can resume an invocation from a durable session event history when the caller supplies the original `invocationId` and the same compatible workflow is reconstructed. That capability alone does not establish exactly-once execution for app side effects.

## Process-death semantics at node boundaries

| Boundary at process death | What a future ADK replay can do | Sing's required policy |
|---|---|---|
| Before a node's durable final event | Treat the node as unfinished and run it again. An in-flight model request may therefore be sent again; its cost and output are not recoverable from a transcript. | Only pure/read-only work may be automatically rerun. Never claim an in-flight model call is exactly-once. |
| After a read-only node's final event is durably appended | Reconstruct and replay the recorded output without executing that completed node again. | Safe only when the event is complete, persisted, and belongs to the same workflow version and execution. |
| During a tool call, after dispatch but before its result event is durable | The event log can contain the call without a completed result. Resume/replay may need to execute unfinished work again; the session API does not atomically commit the tool's external effect with the function response. | Treat outcome as unknown. Do not automatically redispatch a non-idempotent tool. Require a durable idempotency/reconciliation contract before such a tool can participate. |
| During proposal creation, after the proposal write but before the node result is durable | Replay can repeat the proposal-creation command. ADK session persistence cannot atomically commit the proposal row and the ADK event. | Proposal creation must be idempotent under an app-owned key scoped to profile + execution + node/action, with the key and proposal committed in one Room transaction. Until then, no automatic replay of this boundary. |
| After proposal creation and its result event are both durable | The recorded node result can be replayed; the proposal remains canonical in Room. | Resume may display/reference the existing proposal, but must never confirm or apply it. |
| After a user decision | The decision is app data, not ADK state. | Read the canonical Room decision. Applying a proposal remains a separate explicit user action through the existing proposal lifecycle/UI; workflow resume never applies it. |
| At a `requestInput` interrupt | ADK records an interrupt event and expects a later response tied to its interrupt ID and original invocation ID. The workflow must be reconstructed compatibly to continue. | Not enabled. A future implementation must persist the interrupt, response and execution ownership before exposing a pause to the user. |

A missing or ambiguous result is **unknown**, not failed and not safe to retry. Restore must fail closed: it may resume only a node proven pure/read-only or protected by a durable idempotency/reconciliation protocol. It must not infer completion from the transcript, repeat an unsafe tool, create a second proposal, or apply a proposal.

## Ownership and future implementation boundary

- **Room remains canonical** for chat transcript, proposals, proposal lifecycle, user decisions and profile ownership. ADK events are execution evidence/working context, never a second domain source of truth.
- If a concrete workflow later requires restart recovery, use a separate app-owned implementation issue. Persist ADK session events through a custom `SessionService` adapter backed by the existing Room database (using ADK's `SessionJson` only for ADK event/state serialization); do not adopt ADK's Android-only `RoomSessionService` as a cross-platform dependency and do not use Vertex as local persistence.
- Keep a separate app-owned execution ledger for workflow identity/version, execution status, profile owner, interruption identity, and side-effect idempotency/reconciliation. Scope every record by profile/account and execution. Do not put proposals or user decisions in this ledger.
- Use transactional idempotency for every mutating boundary: proposal creation and its idempotency record must commit atomically in Room. No direct user-data mutation or proposal application is permitted from a workflow node.
- Persist/flush each final ADK event before acknowledging the corresponding boundary. Partial streaming events are not checkpoints. On restore, verify profile ownership, workflow definition/version, session identity and event integrity before replay.
- A workflow-definition or persisted-state version mismatch must stop automatic resume and leave the execution interrupted for explicit recovery; never guess a migration or run a newer graph over an older execution.
- Android and JVM Desktop must use the same app-owned persistence contract and pass the same restart/replay tests. Platform-specific storage adapters may differ, but behavior and transaction guarantees may not.

## Compatibility and stability

The decision is based on the exact pinned `google-adk-kotlin-core:2.1.0` line, not on a floating latest API. Relevant implementation points are `Runner.runAsync(invocationId)`, `ResumabilityConfig`, `workflow/ResumeScan`, `workflow/NodeRunner`, `SessionService`, `SessionJson`, and Android-only `sessions/room/RoomSessionService`. The workflow replay scanner is framework-internal implementation, not an app-owned durable format. Treat ADK upgrades as compatibility changes: re-read these APIs and rerun the crash/restart matrix before enabling resumability. ADK's session JSON format is not a substitute for an app-owned schema/version migration contract.

## Reconsider GO when

A real product operation requires a human pause across process death, and its workflow has:
1. explicit product value that cannot be served by the existing proposal UI and a fresh bounded run;
2. stable workflow/version identity and profile-scoped Room persistence;
3. transactional idempotency/reconciliation for every mutating node;
4. restart tests at every boundary in the table on Android and JVM Desktop, proving no model/tool side effect is replayed unsafely and no proposal is applied;
5. an explicit policy for unknown outcomes, incompatible versions, account changes and deleted conversations.

Only then create a separate implementation issue. This research issue does not authorize persistence implementation or enabling `requestInput`.

# References

- [ADK Kotlin 2.1.0 Runner](https://github.com/google/adk-kotlin/blob/v2.1.0/core/src/commonMain/kotlin/com/google/adk/kt/runners/Runner.kt)
- [ADK Kotlin 2.1.0 ResumabilityConfig](https://github.com/google/adk-kotlin/blob/v2.1.0/core/src/commonMain/kotlin/com/google/adk/kt/agents/ResumabilityConfig.kt)
- [ADK Kotlin 2.1.0 ResumeScan](https://github.com/google/adk-kotlin/blob/v2.1.0/core/src/commonMain/kotlin/com/google/adk/kt/workflow/ResumeScan.kt)
- [ADK Kotlin 2.1.0 SessionService](https://github.com/google/adk-kotlin/blob/v2.1.0/core/src/commonMain/kotlin/com/google/adk/kt/sessions/SessionService.kt)
- [ADK Kotlin 2.1.0 SessionJson](https://github.com/google/adk-kotlin/blob/v2.1.0/core/src/commonMain/kotlin/com/google/adk/kt/sessions/SessionJson.kt)
- [ADK Kotlin 2.1.0 Android RoomSessionService](https://github.com/google/adk-kotlin/blob/v2.1.0/core/src/androidMain/kotlin/com/google/adk/kt/sessions/room/RoomSessionService.kt)
- [Sing ADK runtime decision](2026-12-18-the-agent-runtime-is-google-adk.md)
- [Sing ADK session ownership decision](2026-12-18-the-conversation-memory-is-adks-session.md)
- [Epic #3893](https://github.com/gazon1/sing/issues/3893)
