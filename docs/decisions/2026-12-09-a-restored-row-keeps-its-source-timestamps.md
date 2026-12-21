---
title: "A restored row keeps the timestamps of the archive it came from"
date: 2026-12-09
status: accepted
tags: [backup, data]
---

# A restored row keeps the timestamps of the archive it came from

## Context

The backup payload carries the source's own `created_at` and `updated_at` for every row:
the exporter writes `TaskEntity.toDto()`, and the DTO holds both timestamps. The importer
then threw the second one away — `BackupImporter.applyRows` wrote `updated_at = now` for
every task, project, note, tag, view, group, saved search, reminder, checklist item, time
entry and attachment it wrote.

The performance report in #2981 found the consequence: after a restore every task carries
the same `updated_at`, and the related-task picker — which takes its candidates from
`ORDER BY updated_at DESC` — has no order left to follow. The two pictures the harness
measures (the state the restore leaves, and the dataset's own order) came out the same,
because the first one had no order in it.

The question this record answers is the one the issue asked for: what does `updated_at`
mean for a restored row, and is the current behaviour correct?

## The evidence

**The payload's timestamp is the source's modification time, not the export time.** The
exporter reads the row and writes the row's own `updated_at` into the DTO; nothing in the
export path substitutes the export clock. The export clock is the archive's *cursor* and
lives in the manifest and the cursor file, not in the rows.

**Nothing in the sync protocol needs the restore time instead.** Sync resolves conflicts
with the HLC (`sync_hlc`, `SyncColumns.hlc`), never with `updated_at`: the sync package
does not read the column at all. The server keeps its own monotonic `updated_at` column
(`greatest(t.updated_at, …)` in `sync_apply_ops`), and the pull path walks the event log by
`lsn`, not by `updated_at`. A restored row is pushed as a local change because its sync
columns come back empty (`SyncColumns()`), not because of its `updated_at`.

**The importer was already inconsistent.** `profiles` and the chat transcript were written
with the timestamps the payload carries — `restoreConversation` passes `conversation.updatedAt`
straight through — and `BackupChatRoundTripTest` asserts it: *"the conversation's last change
must survive"*. The rows that lost their timestamps were the rows that went through
`applyRows`. The house contract was therefore already "the source's last change survives";
the tasks contradicted it.

**The loss is user-visible in more than one place.** The full-text search orders by
`updated_at DESC`; the related-task picker takes its candidates from the same order; the
notes list orders by `sort_order, updated_at DESC`; and the agenda's *stagnant* selector
(`Selector.Stagnant`) matches a task the person has not touched for 21 days by comparing
`now - updatedAt`. A restore that stamps every row with the restore time makes every
restored task look brand new: none of them is ever stale, none of them has a place in the
search order, and the order among them is whatever SQLite's sort happened to produce.

**The incremental backup agrees.** The delta planner fingerprints each row by its JSON,
and the JSON holds `updated_at`. After a restore that kept the source's timestamps, the
next export sees the rows it already exported and writes no delta — the honest answer to
"what changed since the last export" when nothing changed. With `updated_at = now` every
row differs, and the delta re-carries the whole profile.

## Idea

1. **Keep the reset.** The restore is a write to this device, and the row's timestamp is
   the moment this device last touched it. Every restored row is the freshest thing in the
   account, which is at least consistent.
2. **Keep the source's timestamps, and document the contract.** The archive is a copy of
   the person's content; `updated_at` says when *they* last changed the row, and the copy
   does not get to rewrite that.
3. **Split the two clocks.** Keep the source's `updated_at` for the order the person sees,
   and stamp the restore time into a separate column the engine owns.

## Decision

**Option 2: a restored row keeps the timestamps the archive carries. The restore time is
not written over `updated_at`.**

The importer no longer takes a clock at all: there is nothing left for it to say. The rows
that went through `applyRows` now read like the rows that never did — the profiles and the
chat transcript — and the whole importer writes one rule.

**Option 3 is rejected as a separate column.** The engine's state of a row is already
carried by the sync columns: a restored row comes back with `SyncColumns()` —
`LOCAL_ONLY`, no HLC, no server version — and the sync engine pushes it as a local change
with a clock minted at the push. A second timestamp column would say the same thing in a
place nothing reads.

**Option 1 is rejected because it loses information the archive carried.** A backup is
made to be restored; a restore that changes a row's content — here, the moment the person
last touched it — is not a faithful restore. The person who restores a profile onto a new
phone wants their tasks, their notes and their *order*, not a profile where everything was
modified at the moment of the restore.

## Rationale

The deciding evidence is the inconsistency: the chat transcript already kept its
timestamps, and a test has said so since the transcript was added. The reset in `applyRows`
was not a decision about the meaning of `updated_at` — it was what a writer that had the
clock at hand did with a column it could stamp. Making the whole importer follow the rule
the transcript already followed removes a special case rather than adding one.

The performance report is a symptom, not the reason: the picker is not slower because of
the timestamps, it is *wrong* about which tasks are recent, and the same wrongness reaches
the search results, the notes list and the stagnant-tasks selector. Fixing it for the
picker's sake would have been fixing the harness; fixing it for the person's sake fixes
all four.

## Consequences

- `BackupImporter` no longer takes a `Clock`, and `applyRows` and its siblings write the
  payload's timestamps. The importer's contract is now the same for every row it writes.
- A restored task keeps its place in the search order, in the related-task picker, in the
  notes list and in the stagnant-tasks selector.
- A restored row's `updated_at` can be **older** than the rows the account already had.
  That is the truth of a restore: the row was last changed on the other device, at the
  time it was changed there. A restore that keeps existing rows keeps the account's newer
  rows as they are, and the archive's rows land beside them, not over them.
- The next export after a restore writes no delta for the restored rows, because their
  fingerprints are the ones the last export already wrote.
- The contract is executable rather than promised: `BackupRestoreTimestampTest` holds it for
  every kind of row the importer writes (task, project, note, tag, tag group, agenda view,
  reminder, checklist step, saved search, time entry, attachment with and without bytes, and
  the note against the attachment), for a restore into a profile that already holds newer rows,
  for a tag whose name the account already holds, and for the delta that follows the restore —
  the delta is written when a row really changed and is not written when the restored rows are
  the rows the last export wrote.
- The engine's own state is unaffected: a restored row is still a local change the sync
  engine pushes, with the HLC minted at the push.
- The performance harnesses measure two pictures of a restored dataset that are now the
  same picture; their reports say so.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupImporter.kt` — the importer and the rule.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupRowIndex.kt` — the fingerprint a delta compares by.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupTaskDtos.kt` — the DTO that carries the source's timestamps.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupChatRoundTripTest.kt` — the oldest witness of the contract.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupRestoreTimestampTest.kt` — the contract, held for every writer the importer has.
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/database/FtsDao.kt` — the search order that reads `updated_at DESC`.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/agenda/domain/selector/SelectorMatcher.kt` — the stagnant selector that reads the same column.
- `infra/supabase/migrations/2026-10-07-sync_schema.sql` — the server's own monotonic `updated_at`, and the HLC that decides conflicts.
- `docs/decisions/2026-11-24-related-task-picker-ordering-edge-read.md` — the earlier record that named the flattened restore as the state it measured.
- `docs/architecture/backup.md` — what the archive carries, and what a restore writes back.
