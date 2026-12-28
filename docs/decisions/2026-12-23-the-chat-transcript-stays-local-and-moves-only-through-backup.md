---
title: "The chat transcript stays local and moves only through backup"
date: 2026-12-23
status: accepted
tags: [ai, chat, sync, backup, privacy]
issue: 3790
---

# The chat transcript stays local and moves only through backup

## Context

The AI chat introduced by PR #3781 has two distinct kinds of state:

- the application transcript in Room: `chat_conversations` and `chat_messages`;
- the ADK session: process-local working memory reconstructed from a bounded selection of transcript text.

The transcript is durable and is already included in Backup payload v9. The Sync Engine does not carry it. Issue #3790 asks whether that boundary should change and, if so, what the cross-device contract would be.

The existing data model is not a sync-ready document model:

- conversation and message rows are scoped by the profile's `user_id`;
- message IDs are primary keys, and message insertion is append-only;
- `(conversation_id, position)` is unique, while `position` is a locally allocated integer;
- there are no HLC, sync status, server version, or deletion-tombstone fields;
- the sync protocol currently has no chat document type or server-side chat storage.

The archive and Sync Engine also represent different user actions. Backup is an explicit export/import artifact; Sync Engine is automatic account-level replication.

## Decision

**Do not synchronize chat transcripts through the Sync Engine. Keep the transcript local to its profile on each device, and retain Backup as the explicit supported transfer mechanism.**

This is a deliberate product and data-boundary decision, not a temporary omission to be filled by adding chat tables to the current sync registry.

### Data contract

| Data | Owner and identity | Cross-device behaviour |
|---|---|---|
| Conversation transcript rows | Profile-scoped Room data; conversation `id` identifies a conversation, `user_id` identifies its local profile owner | Local only; transferred only by an explicit Backup export/import |
| Message rows | Same profile owner; message `id` identifies a message and `conversation_id + position` orders it within its conversation | Local only; transferred with its conversation by Backup |
| ADK session and tool/runtime events | ADK runtime; session identity is derived from the application conversation identity and owner | Never synchronized; process-local working memory is rebuilt from the local transcript under the existing bounded seed rules |
| Provider credentials, endpoint secrets and API keys | Protected profile/security storage | Never included in transcript sync or Backup transcript payload |

The transcript means the rows already persisted by the chat feature. This decision does not expand the transcript to include raw ADK event logs, tool execution payloads, hidden reasoning, provider request/response metadata, or credentials.

### Ownership and identity

The local ownership boundary remains the profile's `user_id`. Conversation and message IDs remain stable within the local database and Backup format. No account-level owner mapping is introduced, because no remote transcript is stored.

A Backup restore continues to apply its existing ownership checks: it must not move or overwrite a row owned by another profile. The restore writes the imported transcript under the destination profile according to the Backup contract.

### Conflicts

There is no cross-device conflict resolution because there is no automatically replicated chat state.

Do not apply the Sync Engine's per-field HLC last-writer-wins policy to chat rows. Messages are append-only facts, not mutable task-like documents; the local integer position is unique per conversation but is not a globally allocated ordering key. Concurrent appends from two devices could claim the same position, and a whole-row or per-field LWW merge could silently replace or reorder transcript content.

Within one device, existing Room transaction and DAO rules remain authoritative. Duplicate message IDs and duplicate conversation positions continue to fail rather than silently overwrite history.

### Deletion

Deleting a conversation on a device deletes its messages through the existing Room foreign-key cascade. This deletion is local and is not propagated to another device.

Backup retains its own explicit restore/removal semantics. No server tombstone, remote delete feed, or retention clock is added. Profile reset continues to remove that profile's local chat rows.

### Protocol compatibility and server storage

No changes are made to:

- `DocType`, sync capabilities, `SyncDocumentWriter`, `SyncDocumentReader`, Outbox, seed composition, or sync shadow;
- `proto/sync/v1/sync.proto` or the JSON sync contract;
- Supabase sync RPCs, allowlists, migrations, or server tables.

The server stores no chat conversations or messages. Existing clients and servers therefore remain wire-compatible; there is no protocol version bump or migration.

### Backup remains the transfer contract

Backup payload v9 continues to carry `chat_conversations` and `chat_messages`. The existing snapshot, ownership, foreign-key, message-order, and interrupted-turn rules remain in force. Backup is explicit and user-controlled; it is not a background sync substitute.

## ADK 2.2.0 assessment

The decision above is not a workaround for a missing feature in ADK 2.1.0. It is an application data-boundary decision and remains valid with the ADK 2.2.0 upgrade delivered by [PR #3891](https://github.com/gazon1/sing/pull/3891) ([ADK Kotlin 2.2.0 release](https://github.com/google/adk-kotlin/releases/tag/v2.2.0)).

ADK 2.2.0 adds useful session/runtime capabilities, but none changes the ownership or transfer contract for the application's transcript:

- **`RunConfig.sessionLoadConfig`** controls which existing session events are loaded for a run (for example, a bounded recent-event window or an `afterTimestamp` cutoff). This is a runtime context-loading policy. It does not make the transcript an application-owned, portable data format, define cross-device identity or append ordering, or provide replication and deletion semantics.
- **`BufferedSessionService`** wraps a delegate `SessionService` and persists appended events asynchronously, in order, with retry/flush behaviour. It is a buffering/persistence decorator, not a storage backend by itself: durability still depends on the delegate. It does not provide Sync Engine integration, Backup semantics, or a cross-device conflict contract.
- **There is no ready-made Kotlin `DatabaseSessionService`** in the documented ADK Kotlin session-service implementations. Kotlin documents `InMemorySessionService` and `VertexAiSessionService`; the latter is JVM-only and depends on Google Cloud Agent Runtime, so it is not a shared local Room solution for Android and JVM Desktop. The documented `DatabaseSessionService` support is for Python and Go, not Kotlin.

Therefore, upgrading ADK does not change the distinction between:
1. the **application transcript**, owned by Sing and stored in Room/Backup; and
2. the **ADK session**, owned by the runtime and containing execution context, session state, and tool/runtime events.

The application may change how it constructs, loads, buffers, or reconstructs ADK sessions without changing the transcript's cross-device contract. ADK session state and event history remain runtime implementation details and are not synchronized or added to Backup by this decision.

This assessment is based on the [ADK Kotlin 2.2.0 release](https://github.com/google/adk-kotlin/releases/tag/v2.2.0), the [Kotlin `BufferedSessionService` API](https://adk.dev/api-reference/kotlin/google-adk-kotlin-core/com.google.adk.kt.sessions/-buffered-session-service/index.html), the [Kotlin `GetSessionConfig` API](https://adk.dev/api-reference/kotlin/google-adk-kotlin-core/com.google.adk.kt.sessions/-get-session-config/index.html), and the [ADK session-service implementation matrix](https://adk.dev/sessions/session/).

## Rationale

**The transcript is valuable user content, but that does not make automatic replication the right transport.** ADR `2026-12-06-the-built-in-chat-transcript-is-archive-content.md` established that a transcript must survive an intentional device move. Backup now provides that transfer without making every conversation part of the continuously replicated account dataset.

**The current row model cannot safely express concurrent appends.** A unique integer position is adequate for one local writer. It is not a cross-device ordering contract. Reusing the existing document merge would either reject legitimate concurrent messages or risk hiding one behind a position collision.

**Deletion needs a product promise before a server contract.** Automatic sync would make a local delete a remote destructive operation. Without a defined retention, restore, and multi-device deletion policy, adding tombstones would turn an implementation detail into an irreversible user-visible promise.

**The transcript is a higher-sensitivity dataset than ordinary task metadata.** It contains free-form user text and assistant responses. Keeping it out of automatic sync avoids silently changing where that content is stored and which devices receive it. Backup remains an explicit user action.

**ADK sessions are not portable application data.** They include runtime/tool events and are intentionally reconstructed from a bounded transcript seed. Replicating them would couple devices to ADK's internal event representation and lifecycle.

## Consequences

- A newly installed or newly signed-in device does not receive existing chat history through Sync Engine.
- Users can move chat history using the existing Backup export/import flow.
- Deleting a conversation on one device does not delete it from another device or from an earlier Backup.
- No chat schema, sync protocol, or server migration is required.
- The product must not describe chat history as automatically synchronized.
- A future proposal to enable chat sync must supersede this ADR and define, before implementation: account/profile ownership mapping; globally stable append ordering; idempotent message identity; concurrent append behaviour; conversation and message deletion/tombstone propagation; restore-vs-sync precedence; retention and privacy controls; server storage/access policies; protocol capability and old-client behaviour; and tests proving no transcript loss or cross-profile disclosure.

## Links

- #3790 — the decision question.
- `specs/017-ai-agent-architecture/spec.md` — AI runtime and transcript contract.
- `docs/decisions/2026-12-06-the-built-in-chat-transcript-is-archive-content.md` — Backup v9 transcript contract.
- `docs/architecture/sync.md` — current Sync Engine document model and conflict policy.
- `core-database/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/data/ChatConversationEntities.kt` — local identities, append-only messages, and position constraint.
- `proto/sync/v1/sync.proto` — unchanged sync wire contract.
