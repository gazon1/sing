---
title: "The unread count is a question about the rows"
date: 2026-12-11
status: accepted
tags: [architecture, ai, chat, database]
---

# The unread count is a question about the rows

## Context

The chat is the one place where the app can finish a piece of work while the reader is
looking somewhere else: a turn that was asked before the reader left the screen finishes
afterwards, and the answer waits. Telling the reader that something is waiting needs a
count, and a count is the easiest thing in an app to get wrong in three ways:

- a counter in memory (`var unread = 0`) is gone after a restart, so the badge is empty
  exactly when the reader comes back to the app;
- a counter in the ViewModel is gone when the screen is, which is the moment the count
  starts to matter;
- a counter that the transcript keeps beside the transcript is a second source of truth
  about the same rows, and the two drift.

The transcript already keeps the rows of the conversation, and a row already knows when it
was written. What it did not know was whether the reader had seen it.

## Idea

Three owners could hold the number:

- **The ViewModel.** It sees the replies as they arrive, so it could count them. It also
  dies with the screen, so it cannot answer after a restart — and the reader who opens the
  app again is exactly the reader who needs to be told.
- **A counter in the transcript's own table.** A row with a number, updated when a reply
  lands. It survives a restart, but it is a second fact about the rows, kept next to them.
- **The rows themselves.** Every reply carries the marker "the reader has seen this", and
  the count is the number of rows without it.

## Decision

**The unread count is derived from the rows: `chat_messages.seen` is the marker, and the
count is the number of assistant replies that are still unmarked.**

The rules that follow from it:

1. **A reply is written unseen.** The transcript writes the assistant's row with the marker
   off, because nobody has read a text that has not been written yet.

2. **Being on the screen is what marks a reply.** The chat screen says "the reader is here"
   when it appears and "the reader is away" when it goes, and the transcript is marked while
   the reader is here. The screen does not count anything; it says whether it is on screen,
   and the rows answer the count.

3. **A reply that is still being written is not counted.** Its text is not there yet, so it
   is not a reply nobody read either. The marker is left alone for the same reason: a
   marker that claimed a half-written reply had been read would make the answer that lands
   after the reader walked away look like one they had read.

4. **The badge is on the menu entry, not on the chat screen.** The two cannot both be
   telling the truth at the same time: being on the screen is what marks the replies as
   seen, so a badge inside the chat would always read zero. The badge is for the reader
   who is somewhere else, and the place they are somewhere else is the menu.

5. **The count follows the profile.** The rows are owned by a profile, so the count is
   scoped to the profile the reader is on, exactly like every other read of the transcript.

6. **An upgraded transcript is read.** The column's default is *seen*: the reader of an
   existing transcript has seen it, and an upgrade must not greet them with a badge of
   replies nobody is waiting for.

## Rationale

- **The count cannot drift from the rows.** There is nothing to keep in step: the count is
  a query over the rows, and the rows are the transcript.
- **It survives a restart without a restore step.** The marker is a property of a row, so
  the answer after a restart is the same answer the database gives, not a reconstruction
  from something the process forgot.
- **It answers the question the reader actually asks.** "Is something waiting for me?" is a
  question about the replies, and a reply that landed while they were away is the only
  thing that makes it true.
- **The screen stays thin.** The screen says whether it is on screen; it does not count
  replies, and it does not keep a number that has to be corrected when a reply lands.

## Consequences

### Positive

- The badge is right after a restart, right after a profile switch and right while the app
  is running — the same query answers all three.
- There is one fact about a reply ("has it been read"), not two (the reply and a counter
  beside it).
- A reply that lands while the reader is away is visible from anywhere the menu is, which
  is what makes the turn worth leaving running.

### Negative / costs

- A column, an index-free query and two predicates (`role`, `status`) that every reply has
  to satisfy — the count is a scan over the transcript's assistant rows.
- The screen has to say that it is on screen, and the saying has to be undone when the
  screen goes. A screen that composes the transcript without saying so leaves every reply
  it showed marked unread.
- The marker is a fact about *reading*, and reading is a human activity: the app decides it
  from the screen being visible, which is a convention, not a measurement.

### What a reviewer checks

- A reply is written with the marker off; nothing writes it on except the marker itself.
- A reply that is still being written is neither counted nor marked.
- The badge is not on the chat screen.
- The count is scoped to the current profile.

## Links

- `core-database/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/data/ChatConversationEntities.kt`
  — the `seen` column and the two queries
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/database/Migration56To57.kt` — the upgrade
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/ChatViewModel.kt` — the reader here/away intents
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/ChatUnreadBadge.kt` — the badge
- `shared/src/commonMain/kotlin/com/singularity/todo/shell/AppMenu.kt` — the entry that carries it
