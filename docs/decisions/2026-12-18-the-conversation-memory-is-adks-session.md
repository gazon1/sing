---
title: 'The conversation''s memory is an ADK session, and the transcript stays the app''s'
date: 2026-12-18
status: accepted
tags: [ai, adk, sessions, storage, sync]
issue: '#3777, #3778'
---

# The conversation's memory is an ADK session, and the transcript stays the app's

## Context

Every turn of a chat used to start an empty runtime, and the conversation reached
the model as a block of text the app pasted in front of the question: the last
six exchanges, each cut to two hundred characters, under a header that said
'Conversation so far:'. The model saw a summary of a conversation, not the
conversation - and never the tool calls of the earlier turns, because a text
block does not carry them.

ADK has the missing half: a `SessionService` and a `Session` that hold the
events of a conversation, and a runner that feeds the session's events back into
the model request. A session is a real memory of a real conversation, on both
platforms the app ships: ADK's core is multiplatform, and the session services it
publishes are local (in memory) or remote (Vertex AI).

The question this ADR answers is where the conversation *lives*, and what happens
if the app ever moves its storage into ADK.

## Idea

1. Keep the text block: the app pastes the conversation in front of every
   question, and ADK's session is unused.
2. Make the session the conversation's memory, seed it from the app's own
   transcript, and keep the transcript where it is.

## Decision

Option 2. **The session is the working memory; the transcript is the record.**

`AdkSessionService` is a `SessionService` over an in-memory map of sessions, keyed
by the conversation's id. The conversation's id is the app's own
`ChatConversationId` - the id of the row in Room - so the runtime remembers the
conversation by the name the app knows it by, and the second turn of a
conversation is the second turn of *that* conversation.

The app hands the runtime both the name and the words: `AgentSession` carries the
id and the app's transcript, and the session service **seeds** a session it does
not know yet with text events built from the transcript. After that the session remembers the
conversation itself, and the seed is not used again - a seed is a restoration,
not a correction, and a conversation that has grown since the seed was taken must
not be rolled back to it.

**What this means for storage and sync.**

- The session is the runtime's *working* memory. It lives while the app lives.
- Room stores the local transcript, including message content and status. The
  existing Sync Engine does not synchronize chat history.
- A backup can carry the transcript to another device. Restoring a backup is a
  separate operation from synchronization.
- ADK's session services are local or Vertex-cloud. The app retains ownership
  of its durable transcript in Room.
- After a restart, or after restoring a backup into a process with no existing
  session, the next turn seeds ADK from the available text in Room. The seed is
  bounded to 12 messages and 200 characters per message.
- A live session retains ADK events, including tool calls and their results.
  Room's transcript cannot reconstruct those tool events. Restoring the text
  does not replay old requests or tools.

Ordinary synchronization of a conversation across two devices is a future
feature requiring a separate decision about the synchronized data, ownership,
conversation identity, conflicts, deletion, server storage and protocol
compatibility ([#3790](https://github.com/gazon1/sing/issues/3790)).

## Rationale

The conversation is domain data. Room records it and lets the reader recover
it after process death independently of the runtime. ADK's session provides
the model with the context of a live conversation, including tool events.

The seed carries the available text from the app. The ADK session key includes
its application, scoped conversation owner and stable conversation id. Session
creation and seeding are serialized, so the first creation installs the seed
once and later seeds leave the live session alone. There is no pending seed
collection.

A named session remains in memory for the life of its local conversation in the
process. The store observes Room conversation identities and releases a session
if its row disappears or changes owner. Creation also checks current ownership.
One-shot agent requests use their own session store for the duration of the run.
There is no time- or count-based eviction of live conversations.

## Consequences

- Within a live session, earlier tool calls and results can reach the model.
- After recreation, the model receives the bounded textual seed. Earlier tool
  events are unavailable. Any textual description of their results is carried
  only if it exists in the retained transcript.
- Room retains the durable local record and its backup and restore path.
- A failed transcript restoration prevents a new turn from starting.
- A conversation the app starts fresh gets a fresh session. A restored
  conversation uses its existing id to seed a new session when needed.

## Links

- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkSessionService.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/contract/AgentSession.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/ChatTurn.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/ChatViewModel.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/persistence/ChatTranscriptWriter.kt`
- `docs/decisions/2026-12-18-the-agent-runtime-is-google-adk.md`
