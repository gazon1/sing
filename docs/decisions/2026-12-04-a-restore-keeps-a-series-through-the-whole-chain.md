---
title: "A restore that keeps a series keeps it through the whole chain"
date: 2026-12-04
status: open
tags: [backup, restore, import, tasks, series]
issue: "#3334"
---

# A restore that keeps a series keeps it through the whole chain

## Context

The restore that keeps the rows the account already holds filters the archive
row by row. For a task that belongs to a series the unit had to become the
series: a series is restored whole or not at all, because a series restored
from half of itself says two things about one piece of work — what the account
has and what the archive had.

The first repair of that rule decided the series per payload. The answer came
from the payload itself: the series the account holds a member of was derived
from the members the payload carried and the account already had. Two holes
came out of that:

- A restore is not always one payload. An archive is a base and the changes
  that follow it, and the importer applies the chain inside one transaction
  with one set of bookkeeping. The base may carry the member the account has,
  and the change behind it the member the account does not have — the change
  then sees a payload with no member the account holds, derives no held
  series, and writes the rest of the series into a series the account holds.
  The order decided the answer, and neither order was right: with the base and
  the change swapped, the base wrote the member into the held series.
- The rows that hang off a task are written on their own, and the link tables
  carry no foreign key. A task that was left out of a held series took its tag
  links and its dependency edges with it: the links of a task that is not there
  are links to nothing, and nothing in the database said so.

The rule of the row still stands for everything else: a task that is kept
because the account holds it keeps its own links, and the archive's links for
it are written when the account does not have them. That is the choice of
`2026-11-04-a-restore-can-keep-the-rows-the-account-has.md`, and it is not
changed here. What changes is the task that is left out because its series is
held: that task does not exist after the restore, and nothing that names it
may be written.

## Decision

The restore decides about a series once, before it writes anything, and every
payload of the chain obeys that decision.

- `BackupExistingRows` carries the snapshot of the rows the account holds:
  the ids by kind, and the series of the task rows (the task id to the series
  id). The series the account holds a member of is read from the account's own
  rows, so the answer holds even when the payload carries none of the members.
- `BackupImporter` reads that snapshot once, inside the transaction of the
  restore, and filters every payload of the chain against it. The base and the
  changes behind it are filtered against the same answer.
- `BackupKeptRows` holds the decision for the whole restore: `keepSeries`
  records a series that is kept as a group, and `seriesKept()` hands that
  decision to the payload behind. A series the base kept is kept by the change
  too, whichever payload carried the member the account has.
- `BackupKeptRows.excludeTask` records the task rows the restore left out
  because their series is held, and `excludedTasks()` hands that set to the
  rows that hang off a task.
- The rows that hang off a task that was left out are not written:
  `task_tags`, `task_dependencies` (both ends of the edge),
  `task_reminders`, `time_entries` and `checklist_items`. The rows of the
  kinds that do not hang off a task keep their own, row-level behaviour.

## Rationale

- The snapshot is read once, before anything is written, because "already
  there" means the account as the restore found it. A decision that a payload
  makes out of the payload's own contents is a decision the next payload can
  contradict.
- The decision is recorded in the bookkeeping, not recomputed per payload,
  because the chain is one restore: the base and the changes behind it are one
  operation with one meaning.
- A task that was left out takes its links with it because the links name a
  task that is not there. The alternative — a link to a task the restore did
  not write — is a row the database cannot explain, and the DAO cannot even
  see it, since the links are read through the tasks of the user.
- Both ends of a dependency edge are checked: an edge that names the task
  that was left out, whichever end it is, names a task that is not there.

## Consequences

- The series the account holds is now the same before and after the restore,
  whatever the archive carries and whatever order the chain carries it in.
- A restore that keeps the rows the account has reports fewer kept rows when
  the account holds a series: the members that are not restored are neither
  written nor counted as kept — the account never held them.
- The rows that hang off a task that was left out are not written, so a restore
  that keeps a series leaves no link to a task it did not restore.
- The importer reads the task rows of the account once more, next to the ids it
  already read: one more statement per restore that keeps the rows.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupKeptRows.kt` —
  the snapshot of the account, the filter and the bookkeeping of the restore.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupImporter.kt` —
  the snapshot is read once and every payload of the chain is filtered against
  it.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupKeepExistingChainTest.kt` —
  the chain of a restore, and the links of a task that was left out.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupKeepExistingTest.kt` —
  the rows the account holds, row by row.
- `docs/decisions/2026-11-04-a-restore-can-keep-the-rows-the-account-has.md` —
  the restore that keeps the rows the account has; the unit for the rows that
  hang off a task.
- `docs/decisions/2026-12-03-a-generic-update-may-not-change-a-series-membership.md` —
  the series as the unit of a membership change.
