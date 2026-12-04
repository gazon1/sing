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
- The parent link of a task was resolved against the tasks the chain carries,
  and the chain carries more than the restore leaves behind: a removal in a
  change takes a task out that the base wrote. The tasks table carries no
  foreign key and no cascade, so a child that kept its link to a task the
  chain took out was left pointing at a task that is not there — and a
  dangling parent id hides the child from every list that asks for top-level
  tasks. The children the account already holds are in the same case: the
  restore is what took their parent away.
- The set the parent links are resolved against was built from the chain
  alone, and the account's own task rows were not in it. A restore is
  additive everywhere but the removals, so a task the account holds is there
  afterwards — and a child the archive brings may name that task as its
  parent. The archive does not have to repeat the parent, and the child must
  not be pushed to the top level because the archive did not mention it.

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
- `BackupKeptRows` holds the decision for the whole restore:
  `planExclusions` records the task rows the chain leaves out, and
  `excludedTasks()` hands that set to the rows that hang off a task.
- The plan is computed over the whole chain before the first row is written.
  `planExcludedTasks` walks the base and every change behind it, in the order
  the chain is applied, and answers one question: which task rows does the
  chain leave out? A task row that names a series the account holds a member of
  travels neither way — the series is kept whole. The plan is decided per task,
  not per row: a task the chain carries in more than one payload is one task,
  and one payload naming a held series is enough to say that the task stays
  out.
- Because the plan comes before the first write, the rows that hang off a task
  are filtered against the whole chain, not against the payload that carries
  them. A link in the base that names a task the change behind it leaves out is
  filtered too — otherwise it is written before the change has been seen, and
  nothing takes it back.
- The rows that hang off a task that was left out are not written:
  `task_tags`, `task_dependencies` (both ends of the edge),
  `task_reminders`, `time_entries` and `checklist_items`. The rows of the
  kinds that do not hang off a task keep their own, row-level behaviour.
- The parent link of a task that travels is resolved against the tasks
  that are still there when the chain has run, not against the tasks the chain
  carries. The set starts from the task rows the account holds before the
  restore and folds the chain into it, in the order the chain is applied: a
  payload's tasks are written first and the removals of that payload go after
  them, so a task that is taken out and written again further down the chain
  is there at the end, and the answer keeps it. The ids the plan leaves out
  are subtracted from that set, because a task that was left out is not
  written either. A restore that keeps the rows the account holds drops the
  removals whole — it was asked to leave what is there alone — so nothing is
  taken out of the set there.
  A child of a task that is not there comes back as a top-level task: a task
  that was left out because its series is held and a task the chain took out
  are one case. A dangling parent id would hide the child from every list that
  asks for top-level tasks.
- The rows the account holds are part of that set, and they are part of it for
  a reason: a restore is additive everywhere but the removals, so a task the
  account holds is there afterwards, and a task that is there is a parent a
  child can point at. The archive does not have to repeat the parent — a
  child whose parent the account already holds keeps its link.
- The set is the importer's answer to one question: which tasks are there
  when the restore has run. It is not a reading of the database after the
  fact: it covers the profile being restored and the chain behind the
  archive, and it is computed before the first write. Two things are worth
  keeping apart — the tasks present in the database after the restore, and
  the tasks considered valid parents. A parent link is kept only when the
  parent is in the set, so the second is the first, narrowed by the plan and
  by the removals of the chain.
- A task the chain takes out takes the children that point at it with it: the
  link is taken away when the row goes. The children the restore writes are
  covered by the resolution above, and the children the account already holds
  are covered by the statement that clears the link — the restore is what took
  their parent away, and a link to a task that is not there is a link to
  nothing. A task the chain takes out and writes again is there at the end, so
  its children keep their link: the set of the tasks that are there is the same
  one the parent links are resolved against.

## Rationale

- The snapshot is read once, before anything is written, because "already
  there" means the account as the restore found it. A decision that a payload
  makes out of the payload's own contents is a decision the next payload can
  contradict.
- The decision is recorded in the bookkeeping, not recomputed per payload,
  because the chain is one restore: the base and the changes behind it are one
  operation with one meaning. The plan is computed over the whole chain
  before the first write, because the rows that hang off a task are filtered
  against it: a link written for a task the chain leaves out is a link to
  nothing, and the link tables carry no foreign key to say so.
- A task that was left out takes its links with it because the links name a
  task that is not there. The alternative — a link to a task the restore did
  not write — is a row the database cannot explain, and the DAO cannot even
  see it, since the links are read through the tasks of the user.
- Both ends of a dependency edge are checked: an edge that names the task
  that was left out, whichever end it is, names a task that is not there.
- The parent link is resolved against the state of the whole chain, because a
  removal in a change reaches back into the base: the base's children are
  written before the change behind them is seen, and the tasks table carries
  no foreign key and no cascade that would take such a link back.
- The link of a child of a task that is gone is taken away, and not only for
  the children the restore writes: the account's own children would keep a
  link to a task that is not there, and the restore is what took the parent
  away.

## Consequences

- The series the account holds is now the same before and after the restore,
  whatever the archive carries and whatever order the chain carries it in.
- A restore that keeps the rows the account has reports fewer kept rows when
  the account holds a series: the members that are not restored are neither
  written nor counted as kept — the account never held them.
- The rows that hang off a task that was left out are not written, so a restore
  that keeps a series leaves no link to a task it did not restore.
- The importer reads the task rows of the account once more, next to the ids
  it already read: one more statement per restore. A restore that keeps the
  rows the account holds has read those ids already, so it reuses them.
- The plan is computed over the payload rows the chain carries, in memory: no
  statement of its own.
- A task the chain carries in more than one payload is one task, and the plan
  decides for the task: if one of those payloads places it in a series the
  account holds, the task stays out of every payload of the chain, including
  the one that carried it before the series was named.
- A child of a task that was left out is restored as a top-level task, not as
  the child of a task that is not there. The hierarchy the restore cannot
  prove is not restored.
- A child of a task the chain takes out is restored as a top-level task as
  well: the chain's removals are part of the state the parent links are
  resolved against, and a task that is taken out and written again further
  down the chain keeps its children.
- A restore that keeps the rows the account holds drops the removals whole,
  so the parent links there are resolved against the account's own task rows
  plus the tasks the chain carries, without a removal — nothing is taken out
  of that account.
- A child of a task the account already holds keeps its link: the archive
  does not have to repeat the parent, because the parent is there after the
  restore either way. The set of the tasks that are there is the account's own
  task rows plus the chain — and it is the same set the parent links are
  resolved against.
- The restore leaves no task pointing at a task that is not there: a child of
  a task the chain took out comes back as a top-level task, and a child the
  account already held loses its link to a task that is gone.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupKeptRows.kt` —
  the snapshot of the account, the filter and the bookkeeping of the restore.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupImporter.kt` —
  the snapshot is read once and every payload of the chain is filtered against
  it.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupKeepExistingChainTest.kt` —
  the chain of a restore, and the links of a task that was left out.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupKeepExistingPlanTest.kt` —
  the plan of the whole chain, decided before the first write: a link the base
  carries for a task the change behind it leaves out.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupRemovalParentLinkTest.kt` —
  the parent link of a child whose parent the chain takes out.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupExistingParentLinkTest.kt` —
  the parent link of a child whose parent is a row the account already holds.
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/database/Daos.kt` —
  the statement that detaches the children of a task that is gone.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupKeepExistingTest.kt` —
  the rows the account holds, row by row.
- `docs/decisions/2026-11-04-a-restore-can-keep-the-rows-the-account-has.md` —
  the restore that keeps the rows the account has; the unit for the rows that
  hang off a task.
- `docs/decisions/2026-12-03-a-generic-update-may-not-change-a-series-membership.md` —
  the series as the unit of a membership change.
