---
title: "The row update asks which row of the series says what the work is"
date: 2026-12-05
status: open
tags: [tasks, series, repository, architecture]
issue: "#3334"
---

# The row update asks which row of the series says what the work is

## Context

`TaskRepository.updateWith` is the read-modify-write boundary of a single task
row: the row is read inside the transaction that writes it, the caller's
transform is applied to what was read, and the result is written back.

Around that write sits the repair of the series the row belongs to. A series is
several rows that stand for one piece of work, and the fields that describe the
work — the title, the project, the tags — have to say the same thing on every
row of it. The repair makes them say it: the row that says what the work is
becomes the source, and the rows that disagree with it are written to agree.

The repair used to take the row that was written as that source — the write
called `realignSeries(toUpdate)` — and that is right for a write that changed a
shared field and wrong for one that did not:

- an occurrence-only edit — a due date moved, a completion, a note — says
  nothing about the work, but it bumps the `updatedAt` of the row, and the
  `updatedAt` is what says which row of a series is the newest one;
- so the edit made the edited row the newest row of the series, and the
  repair realigned the whole series to the edited row's shared fields;
- when that row was a stale one — a row another device renamed, a row an MCP
  tool wrote, a row a restore brought in — the series lost the work's title
  to an edit that was about a date. The edit reported success, and the work
  was renamed by it.

The rule that tells the two cases apart already existed, for the batch write of
a series: `TaskSeriesShape.workSourceOf(before, after)` answers that a row
whose shared fields changed is the work, and that a write which changed no
shared field leaves the work as it was. The single-row update did not ask it,
and it realigned to the row it happened to write.

The row itself also had to be read differently. The tags are a shared field of
a series and they live in the cross-ref table, so a row read without them
reads as "this work has no tags" — the comparison between the row before the
write and the row after it would call the absence of a claim a change of the
work.

## Decision

The generic row update asks the same question the batch write asks, over the
whole series, inside the transaction that writes the row.

- `TaskSeriesShape.workSourceFor(before, updated)` is the question in one
  place: `before` is the series as the database held it when the write began,
  `updated` is the row the write is about to store, and the answer is
  `workSourceOf(before, after)`. It is a thin wrapper, not a second rule —
  the rule itself stays in `workSourceOf`, where the batch write finds it.
- `TaskWriterRepositoryImpl.updateWith` reads the row *with* its cross-refs
  (`freshTask`), reads the members of the series the row belongs to, and asks
  the question before the write. The members are read inside the transaction
  that writes the row, for the reason the row itself is read there: the answer
  has to be about the series as the database holds it *now*.
- The row that answers the question is passed to the write explicitly:
  `writeTask(item, workSource)`. The row that was written stays the default —
  it says what the work is now — and a write that *decided* which row says
  what the work is passes that row instead, so the repair follows the work
  rather than the edit.
- The fake answers the same question through the same function
  (`TaskSeriesShape.workSourceFor`), so a test written against the fake holds
  the production code to the same rule and cannot answer a different one.
- A row that stands alone has no series and no work source: the question
  answers nothing, and the repair does nothing. Aligning it to a source would
  give a task another task's work.

Two writers are deliberately left alone:

- the remote write (`TaskRepository.upsert(TaskDocument)`) applies a row that
  arrived from another device, and the document has a contract of its own —
  it says what it carries, shared fields included — so it repairs the series
  to the row it wrote. That is the one write that is *about* what the work
  says.
- the batch write (`TaskRepository.updateTaskOrSeries`) already chose its
  source over the whole series, through the same `workSourceOf`.

## Rationale

- The rule lives in one function, and both sides of the boundary call it. A
  second implementation of "which row is the work" is a rule the fake and the
  production code can drift apart on, and the drift is invisible until a
  series is renamed by an edit about a date.
- The question is asked *before* the write, over the series as it stands. A
  question asked after the write would see the edited row as the newest one
  and could not tell an occurrence-only edit from a change of the work.
- The work source is a parameter of the write rather than a guess inside it.
  The row that was written is the right default for every write that says
  something about the work, and the caller that knows better says so
  explicitly.
- The row is read with its cross-refs, because the tags are a shared field.
  A comparison that saw the emptiness of an unloaded cross-ref table would
  read the absence of a claim as a change of the work — and would realign the
  series to a row that had no tags.

## Consequences

- An occurrence-only edit of a stale row no longer renames the series. The
  series keeps the work it had, and the stale row is realigned to it.
- An edit that changed a shared field still makes the edited row the work,
  and the rest of the series follows it — the repair did that before and
  still does.
- The generic row update reads the members of the series the row belongs to,
  and reads the row with its cross-refs: more reads per write, all of them
  inside the transaction that writes the row.
- A row that stands alone is written as before.
- The remote write and the batch write are unchanged.
- The contract test runs against both implementations — the fake and the Room
  one — so the two answers are held to the same question.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/logic/TaskSeriesShape.kt` —
  `workSourceOf` (the rule) and `workSourceFor` (the question the row update
  asks).
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/data/TaskWriterRepositoryImpl.kt` —
  the guarded read-modify-write, the `workSource` parameter of `writeTask` and
  the series read inside the transaction.
- `shared/src/commonMain/kotlin/com/singularity/todo/test/fakes/FakeTaskWrites.kt` —
  the fake that answers the same question through the same function.
- `shared/src/jvmTest/kotlin/com/singularity/todo/feature/tasks/TaskSeriesWorkSourceContractTest.kt` —
  the work-source contract, run against both implementations.
- `docs/decisions/2026-12-02-the-repository-transaction-owns-the-task-write.md` —
  the transaction the read and the write share, and the rule the batch write
  already followed.
- `docs/decisions/2026-12-03-a-generic-update-may-not-change-a-series-membership.md` —
  the membership and the rule, which the generic update holds to as well.
