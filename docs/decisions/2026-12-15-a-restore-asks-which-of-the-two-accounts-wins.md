---
title: 'A restore asks which of the two accounts wins, and says what it did'
date: 2026-12-15
status: accepted
tags: ['backup', 'architecture', 'ui']
issue: '#2680'
---

# A restore asks which of the two accounts wins, and says what it did

## Context

A restore has always had two ways to end, and only one of them was reachable.
The importer could write the archive over the account (the archive wins) or
leave the rows the account already holds alone and add only what is missing
(`ImportOptions.keepExistingRows`). The second way was implemented, tested and
ADR'd - and invisible: nothing in the application ever asked for it, and the
restore screen offered no choice. The person restoring an archive had one
option, and did not know that another existed.

The result of a restore was equally silent. The importer counted the rows it
kept (`RestoreResult.keptEntityCounts`), and the count went nowhere: a restore
that changed nothing and a restore that failed looked the same on the screen.

Two smaller things sat under the same gap:

- The link between a project and the tag group it inherits was written with a
  plain `@Insert`. A chain whose base and whose change both carry that link
  wrote the same row twice, and the second write failed on the primary key - a
  restore of a perfectly valid archive that ended in a failure.
- The keep surfaces - the filter that narrows the payload and the snapshot that
  says what the account holds - enumerated the kinds of row by hand, in two
  places. A kind added later would not be in either list, and a row of that kind
  would be written over the account's row instead of being kept. The tables
  around them (the rows of a payload, the key of a row) were already
  exhaustive, so the two hand-written lists were the last places where a new
  kind could slip through.

## Idea

Make the choice a question the restore asks and the person answers, make the
answer visible in the result, and take the last two hand-written lists out of
the backup code.

## Decision

- A restore asks which of the two accounts wins. The choice is a mode -
  `RestoreMode.ARCHIVE_WINS` (the default) and `RestoreMode.KEEP_EXISTING` -
  and it is asked in the restore flow, in the settings entry and in the cloud
  restore dialog alike. The mode reaches the importer as
  `ImportOptions.keepExistingRows`, which is where it already lived.
- The copy of the choice says what the mode does, because the two modes differ
  in three ways a reader can get wrong: a kept row keeps the account's version
  (its attachment bytes among them), a removal in the archive is not applied
  when the account's rows are kept, and the unit is the row - a kept task can
  still gain the child rows the archive carries and the account does not have.
- The result of a restore says what it did. `RestoreReport` carries the mode,
  what the archive carried, what was kept, how many attachments came back and
  which attachment ids had no bytes. The screen shows it, so "nothing new, the
  account already held it" is distinguishable from "the restore did nothing".
- The link row of a project and a tag group is written with
  `OnConflictStrategy.REPLACE`. The row is a link between two ids; the same
  link in two payloads of one chain is the same row, and the second write is
  the update the change carries. Every other link table keeps its plain
  insert, because the keep filter decides for those whether a row may travel
  twice.
- The keep surfaces read their kinds from the tables that are already
  exhaustive. The key of a row is read from `rowKeyOf`, and the kinds the
  account holds are read through an exhaustive `when` over
  `BackupEntityKind`. A kind added afterwards does not compile in either
  place.

## Rationale

The alternative - leaving the mode to the importer and letting a future
caller find it - was rejected: the mode existed and nobody used it, because
nothing ever offered it. A capability that is implemented and unreachable is
the defect this issue is about, and adding another caller is not a fix.

The alternative - deciding the mode from the shape of the archive, or asking
only when the account already holds rows - was rejected: the person restoring an
archive knows what they are doing, and the restore screen is where that
knowledge belongs. The default stays archive-wins, so the restore that nobody
asked anything about behaves exactly as it did.

The report was made part of the result rather than a line of the screen: the
screen can be closed and the answer is still there, and the numbers come from
the importer, which is the only place that knows them.

The link row was given REPLACE rather than a filter that lets it travel twice.
The filter already decides for the other link tables, and a rule per table is
two answers to "may this row be written twice". The database's own upsert
semantics answer it once, for the table whose row is a link and not a record.

The exhaustive `when` was preferred over a runtime check for the same reason
the other tables in this package use it: a kind that nobody added to a table is
a compile error, not a row that is silently overwritten.

## Consequences

- The restore flow asks one more question. The default is unchanged, so a
  restore that is not asked behaves as before.
- The report is part of `RestoreResult`, so every caller of a restore can say
  what the restore did - and the screen does.
- The project-tag-group link survives a chain whose base and change both carry
  it. The other link tables are unchanged.
- A new `BackupEntityKind` has to be added to two exhaustive tables before
  the code compiles: the one that reads the account's rows and the one that
  says what a kind's key is. Both were places where a missing kind meant a
  silent overwrite.
- The performance of the snapshot is unchanged: the account's rows are still
  read once, before anything is written, and they are still materialized whole.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/backup/RestoreMode.kt` -
  the two modes and the default.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/backup/RestoreReport.kt` -
  what the restore did.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadRows.kt` -
  the exhaustive tables of the rows of a kind and the key of a row.
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/database/Daos.kt` -
  the link row's upsert.
- Issue #2680 - the follow-ups after the keep-existing mode was implemented.
- Issue #2375 - the keep-existing mode itself.
