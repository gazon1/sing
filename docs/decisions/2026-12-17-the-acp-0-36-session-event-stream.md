---
title: "ACP 0.36 delivers the session's stream as events, and the three new update variants are the session's plumbing"
date: 2026-12-17
status: accepted
tags: [acp, ai, protocol, dependency]
---

## Context

`com.agentclientprotocol:acp` moved from 0.34.0 to 0.36.0. The bump broke the
build in three places, all of them in the one file that speaks the protocol
(`shared/src/jvmMain/kotlin/com/singularity/todo/feature/ai/acp/AcpClient.kt`):

- `ClientSessionOperations.notify` no longer takes a `SessionUpdate` and a
  `_meta`; it takes a `SessionEvent`, and the `_meta` moved INTO the event.
- `notify` is no longer an overridable method with a default implementation;
  a client that implements the interface implements it.
- `SessionUpdate` grew three variants: `SessionMessage`, `SessionMessageChunk`
  and `SubagentUpdate`. The translation out of the protocol's vocabulary is an
  exhaustive `when`, so the compiler named them.

## Idea

The translation file is written so that an upgrade of the library is a diff in
that file and nothing else: the reader sees the same application vocabulary,
because the adapter — not the translation — decides what the reader is shown.
So the question each new variant asks is the same question: is this something
the reader is shown, or is it the session's own plumbing?

## Decision

**`notify` receives the event and drops it.** The 0.36 event is either an
update that is not bound to a prompt, or the one-off marker that says the
session's stream is live from here on. The application has no surface for
either — the first would show the reader text nobody asked for, the second is
a fact about the session that the application does not use. Both are received
and dropped, exactly as the 0.34 notification was.

**The three new variants become the session's plumbing.**

| Variant             | What it is                                                        | Why the reader does not need it |
| ------------------- | ----------------------------------------------------------------- | ------------------------------ |
| `SessionMessage`    | a message exchanged between two sessions                            | the reader is talking to ONE session |
| `SessionMessageChunk` | a chunk of such a message                                       | same |
| `SubagentUpdate`    | the state of a subagent session                                    | the reader asked a question, not for a subagent's state |

All three become `AcpSessionUpdate.SessionSetting` — the application's own
"nothing" for a fact about the session rather than about the answer. They are
not the agent's answer: the answer arrives as `AgentMessageChunk`, which the
translation already reads as a text delta.

The boundary test enumerates the ignored variants, so the three new ones are
in that list too — the test that says "every variant the reader does not need
becomes the application's nothing" now says it about them as well.

## Consequences

- The bump compiles, and the reader sees the same thing as before: the
  application's vocabulary did not change, and the adapter did not change.
- If an agent starts sending its answer as `SessionMessageChunk` instead of
  `AgentMessageChunk`, the reader sees nothing. That is the honest reading of
  the protocol — a message between sessions is not the answer to the reader's
  question — and it is a question the next bump would have to answer.
- The three variants are plumbing the application does not implement: it does
  not advertise the `subagents` client capability, so no agent may send them.
  The translation covers them anyway, because the compiler says so.

## Links

- Files: `shared/src/jvmMain/kotlin/com/singularity/todo/feature/ai/acp/AcpClient.kt`,
  `shared/src/jvmTest/kotlin/com/singularity/todo/feature/ai/acp/AcpSdkBoundaryTest.kt`,
  `gradle/libs.versions.toml`
- Related: `2026-12-17-a-version-bump-is-compiled-before-it-merges.md`
