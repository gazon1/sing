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
not know yet with the transcript's events. After that the session remembers the
conversation itself, and the seed is not used again - a seed is a restoration,
not a correction, and a conversation that has grown since the seed was taken must
not be rolled back to it.

**What this means for storage and sync.**

- The session is the runtime's *working* memory. It lives while the app lives.
- The transcript stays in Room, and Room's sync carries it between devices, as it
  always did.
- ADK's own session services are local or Vertex-cloud; there is **no generic
  cross-device sync** of a session, and there is nothing in ADK that would sync a
  local session to the app's own database.
- Therefore the app does not move its chat storage into ADK. If it ever did, the
  conversation would stop syncing between devices unless the app synced the
  sessions itself - and it would lose the one property the transcript has: it is
  written down, and it is the app's own.
- The seed is what makes the memory survive a restart and a second device: on the
  second device the runtime's memory is empty, and the app hands it the words of
  the conversation that arrived over the sync.

The result is that the model sees the whole conversation - the words *and* the
tool calls of the earlier turns - while the app keeps one copy of the
conversation, in the place it already had it.

## Rationale

The conversation is domain data. It is written down, it is read back, it syncs,
and it must survive the process. That is Room's job, and Room already does it.
ADK's session is a *runtime* facility: it is how a run remembers what came
before, while the run lasts. Treating the two as the same thing would mean either
that the conversation stops syncing, or that the app writes a second copy of every
message in a store that does not sync - and a second copy is a copy that drifts.

The seed is what makes the split cheap. The runtime does not need to be told
anything about the app's storage: it is handed the words of the conversation when
its memory is empty, and it remembers them itself from then on. One read of the
transcript at the start of a conversation, and no per-message bookkeeping in the
app.

The text block went away because it was a lossy copy of the same thing: it cut
every exchange to two hundred characters, it carried no tool calls, and it grew
the request of every turn. The session carries the conversation itself.

## Consequences

- A turn's request carries the conversation, not a summary of it, and the earlier
  turns' tool calls are in it.
- The app's transcript is unchanged: Room, its sync, its restore path, its
  statuses.
- The session store is in memory: a restart empties it, and the next turn seeds it
  from the transcript. The seed is one read of the transcript per conversation,
  not a per-message write.
- A session is keyed by the conversation's id. A conversation the app starts fresh
  gets a fresh session; a restored conversation gets a restored one.
- If the app ever wants the sessions themselves to sync, it has to build that sync
  itself - ADK does not offer one for a local session service.

## Links

- `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkSessionService.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/contract/AgentSession.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/ChatTurn.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/ChatViewModel.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/persistence/ChatTranscriptWriter.kt`
- `docs/decisions/2026-12-18-the-agent-runtime-is-google-adk.md`
