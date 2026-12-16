---
title: Koog removal migration (#3563)
date: 2026-12-16
status: accepted
---

# Context

Parent issue #3563 tracks removing Koog from the model/tool/MCP stack in favour of
app-owned KMP contracts and the already-pinned OpenAI Kotlin client.

# Decision

Migrate in delivery order #3564 -> #3569:

- #3564: inventory + characterization tests (no behaviour change).
- #3565: app-owned contracts in `core/llm/contract` and a Koog-free `ToolCallLoop`;
  retain the Koog implementation as `KoogToolCallLoop` until transport lands.
- #3566: OpenAI Kotlin client transport behind `CompletionPort`.
- #3567: tool execution/recording/model-powered tools off Koog.
- #3568: MCP registrar off Koog.
- #3569: dependency/doc cleanup and a forbidden-import gate.

# Consequences

Historical ADR `2026-09-05-koog-both-platforms.md` is superseded by this note.
