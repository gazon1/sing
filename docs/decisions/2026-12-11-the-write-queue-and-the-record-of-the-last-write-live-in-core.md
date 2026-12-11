---
title: "The write queue and the record of the last write live in core"
date: 2026-12-11
status: accepted
tags: [core, writes, draft, tasks, projects]
issue: 3344
---

## Context

The task detail and the project detail both write a draft, and both write it with
the same three moves: a debounced edit, an explicit flush, and the write the
leaving of the screen asks for. The guarantees they owe the person are the same
too — the writes of one entity go in the order they were asked for, the write
outlives the screen that asked for it, a write that was refused is not tried
again behind the person's back, and one flush is one write.

PR #3333 pulled the ordering out of the task detail's writer and into
`core/coroutines/KeyedWriteQueue`, and both features write through it now. The
*record* of the last write stayed in the features. `TaskDraftSlot` kept a
`WriteRecord` with a `landed` flow and a four-case `WriteDecision`;
`ProjectDetailDraftPersistence` kept a `DraftWrite` with its own values and its
own branch per state of the write. Two shapes of the same answer to "what is
being written right now", in two features that write the same kind of thing.

The three layers of a bridged write stay where they were, and this decision is
about the middle one:

1. **The text field bridge** (`core/ui/textfields`) — the field's UI sync, the
   upstream text, the revision/echo contract and the synchronous
   `flushToUpstream()`.
2. **The keyed write queue** (`core/coroutines`) — the key the writes of one
   entity queue by, the lifetime of a write, and the completion a caller awaits.
3. **The repository and Room** — atomicity, whether the row holds current data,
   the targeted update or the transaction, the version check.

## Idea

- **A.** Leave the records where they are. Each feature keeps the shape that
  fits its own draft.
- **B.** Put the record of the last write next to the queue in core, and let
  both features use it.
- **C.** Put the whole write path of a draft in core: the debounce, the flush,
  the disposal write and the record, as one reusable piece.

## Decision

**B.** `core/coroutines/LatestWrite` is the record of the last write of one
target: the values the write was asked for, the edit it was made for, and how
it ended. The task detail and the project detail both keep one and ask it the
same four questions — is the write still on its way, did it land, was it
refused, and is it the write of these values at all.

The queue keeps the guarantees it already had, and they are stated where they
are implemented: the writes of one target run in the order they were asked for,
so a write that was asked for later cannot finish before the one asked for
earlier; a write belongs to the queue's scope and outlives the screen that
asked for it; and a target that has no write left holds no place in the queue.

## Rationale

- **The two records answered the same question in the same situation.** The
  task detail's flush and the project detail's flush both ask "is the draft
  already on its way, and is it the write of what the draft holds now". The
  answers were written twice, and the two copies had drifted: the task's record
  kept a flow that carried "landed" across two threads, while the project's
  record carried the values inside the write's own result. A drift between two
  copies of one answer is a defect waiting for the case where the copies
  disagree.
- **The record is the queue's neighbour, not the feature's business.** The
  queue orders the writes; the record says which of them is the write the
  screen is waiting for. Neither of them knows what a draft is — the values
  and the count of the edits are the feature's, and they come to the record as
  arguments. That is why the record is generic and the queue is not.
- **The edit belongs to the identity.** A write is identified by the values it
  carries *and* the edit it carries them for. The same text typed again is a
  new edit and a new write: the write that was refused is not retried behind the
  person's back, while the edit that followed it is written. Both features
  counted the edits already — the task detail in its slot, the project detail in
  its draft state — and the count is what the record holds.
- **C is a framework, and the drafts are not alike.** The debounce of the task
  detail and the debounce of the project detail write different things, on
  different clocks, with different answers to "may this write be tried again".
  A shared path would have to carry both shapes and the policy between them,
  and the result would be a piece of core that knows about drafts — the thing
  this decision keeps out of core.
- **A leaves the duplication in place.** Two shapes of the same answer is the
  thing the issue names: the generation, the stale-drop and the record of the
  write were duplicated per feature while the queue they share sat in core.

## Consequences

- `TaskDraftSlot` and `ProjectDetailDraftPersistence` keep their own values
  and their own count of the edits; the record of the last write and the
  decision about it are shared.
- The record holds the values the write was **asked** for. A project write
  reads the draft when it runs and writes the draft as it stands then, so the
  record's values and the written values can differ; the question "is the last
  write the write of the draft as it is now" is therefore answered
  conservatively — a write that was asked for older values is not taken for the
  write of the draft as it is now, and the flush writes the draft again.
- The project's write carries the values it was asked for, and the flush's
  answer to "did the write save the draft" comes from the write the flush
  awaited, not from the record of the last write. The record is mutable: a
  newer write can take its place while the flush waits for its own, and a
  flush that asked the record would report the newer write's values as a
  success while that write is still on its way. A refusal is still not retried
  behind the person's back, and a new edit of the same text is still written.
- The features do not depend on each other: both depend on core, and core
  depends on neither.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/coroutines/KeyedWriteQueue.kt`
  — the queue: the key, the lifetime, the order
- `shared/src/commonMain/kotlin/com/singularity/todo/core/coroutines/LatestWrite.kt`
  — the record of the last write of a target
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskDraftSlot.kt`
  — the task detail's draft write
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/projects/presentation/viewmodel/ProjectDetailDraftPersistence.kt`
  — the project detail's draft write
- `shared/src/commonTest/kotlin/com/singularity/todo/core/coroutines/LatestWriteTest.kt`
  — the record's four answers
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/projects/ProjectDetailDraftFlushTest.kt`
  — the project detail's flush: one flush is one write, and the flush waits for
    the write it asked for
- `docs/decisions/2026-12-01-the-bridged-text-field-flushes-on-demand.md`
  — the bridge layer of the three
- gazon1/sing#3344
