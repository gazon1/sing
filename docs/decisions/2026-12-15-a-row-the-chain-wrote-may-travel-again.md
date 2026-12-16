---
title: 'A row the chain wrote may travel again, when the writer replaces it'
date: 2026-12-15
status: accepted
tags: ['backup', 'architecture', 'database']
issue: '#2680'
---

# A row the chain wrote may travel again, when the writer replaces it

## Context

A restore is a chain: the base goes in first, and the changes behind it go in
after it. A change carries the rows that changed, as whole rows - so a change
behind a base that carried a task carries that task again, in the version the
change says.

The keep filter dropped every row an earlier payload of the chain had written.
The rule was written for the link tables, whose rows are whole: a plain insert
of a row that is already there collides on the primary key, and a restore that
failed over a row it had written itself is a restore that says "nothing
happened" about a restore that did everything else.

But the rule was applied to every kind, and most kinds are not written that
way. A task is written with `TaskDao.upsert` (`@Upsert`), a note with
`NoteDao.upsert`, a project with `ProjectDao.upsert`, and so on: the writer
puts the archive's row where the row it finds stands. For those the second
write is not a collision - it is the update the change carries.

So a restore that kept the rows the account held lost the change. The account
did not have the task, the base wrote it, the change behind it carried the
newer version, and the filter dropped that version: the account ended up with
the state before the change, while the restore reported that it had applied
the whole chain. The order the chain is applied in was broken by the filter,
and nothing said so.

## Idea

The filter asks the writer of the kind what a second write does, instead of
assuming the worst for every kind and reading the answer off the name of the
method.

## Decision

- The writers are read, one by one, from the DAOs' own annotations and SQL,
  and the answer is written down in one table:
  `BackupRowWriter.writerReplacesRow(kind)`.
- A row an earlier payload of the chain wrote may travel again when the
  writer of its kind replaces the row it finds. The second write is then the
  update the change carries, and the chain is applied in order.
- A kind that is not in the table keeps the protection: its row is not
  written twice. That is the safe answer for a writer nobody has read, and a
  kind added later lands there until somebody reads its writer and puts it in
  the table.
- The row the account held at restore start is a different matter and stays
  where it was: the check for it comes first, so the change's version of the
  account's row does not travel either. A restore that keeps the account's
  rows keeps them - the chain's order is about the rows the restore writes.
- The chat messages keep a rule of their own: a message stands at a place in
  its conversation, and the place is what makes it a row.

## Rationale

The alternative - letting every kind travel again - was rejected: a kind
written with a plain insert would collide on the primary key, and the restore
would fail over a row it had written itself. The protection was right for that
writer and wrong for the others, and one rule cannot serve both.

The alternative - making the base's version win - was rejected: it is the
behaviour the filter had, and it is the defect. A chain is applied in order,
and the change behind the base is the later word about the row.

The alternative - asking the database at runtime what a second write does -
was rejected: the answer is a property of the DAO, it is the same for every
restore, and a probe would have to be paid on every restore to learn something
that can be read once, in the source.

The alternative - changing the writers that are not upserts into upserts -
was rejected: the writers are already upserts, and the one table that was not
(`ProjectInheritedTagGroupDao.insert`) was given `OnConflictStrategy.REPLACE`
earlier, for the same reason.

The table is a place that can go stale: a DAO that changes its strategy would
leave the table saying something the code no longer does. The table names the
annotation of every DAO it covers, so the stale entry is visible next to the
writer it describes, and the test over every kind says what the filter does
with a row the chain wrote twice.

## Consequences

- A restore that keeps the rows the account holds applies the chain in order:
  the change's version of a row the account does not have is the version that
  ends up in the database.
- The kinds whose writer does not replace the row it finds keep the
  protection, and a kind added later keeps it too until somebody reads its
  writer.
- The rows the account holds are unchanged by this: they are still kept, and
  the change's version of them still does not travel.
- The table has to be read when a DAO's write strategy changes, and it is
  named per kind so that the change is visible.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupRowWriter.kt` -
  the table: the writer of every kind and what a second write of it does.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupKeptRows.kt` -
  the filter that asks the table.
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/database/Daos.kt` -
  the DAOs the table is read from.
- `docs/decisions/2026-12-15-a-restore-asks-which-of-the-two-accounts-wins.md` -
  the keep-existing mode and the link row that was given REPLACE.
- Issue #2680 - the follow-ups after the keep-existing mode was implemented.
