---
title: 'The account is known before the files of the restore are planned'
date: 2026-12-16
status: accepted
tags: ['backup', 'architecture']
issue: '#2680'
---

# The account is known before the files of the restore are planned

## Context

A restore takes a copy of every attachment file it is about to write over,
before it writes anything. The copy is what lets the restore put the account's
file back when the restore does not land: SQLite's rollback does not reach the
disk, so a file that was written and then rolled back is a file the database
no longer describes.

A copy that cannot be taken is therefore fatal, and it is fatal on purpose: a
file that cannot be copied is a file the restore must not overwrite.

The plan of the files was made before the importer knew what the account
holds. The plan saw the payload of the archive, and every attachment of the
payload whose bytes were intact was a file the restore was about to write.

But a restore that keeps the rows the account holds does not write the file of
such a row: the row stays as it is, its `localPath` stays as it is, and the
bytes on the disk stay as they are. The plan was reserving files the restore
was never going to touch - and a reservation can fail. The account held
`att-1` with a file on the disk, the archive carried `att-1` with other valid
bytes, the person asked to keep what they had, and the copy of the file the
restore was not going to write failed: the restore failed over nothing.

## Idea

The files a restore is about to write are the files of the rows the account
does not hold. So the plan of the files is made against the account the
restore found, and the snapshot the filter uses is the same snapshot.

## Decision

- The snapshot of the rows the account holds is read before the files are
  planned: the importer reads it inside the transaction, before
  `planRestoreFiles`, and the chain that writes the rows is filtered against
  the same snapshot. One read of one table, one answer.
- `planRestoreFiles` takes the ids of the attachments the account holds and
  leaves their files alone: no copy is taken, nothing is moved back, nothing
  is deleted. The row and its `localPath` are not touched either - the filter
  already keeps the row, and the plan keeps the file with it.
- The files that really are written over are still reserved, and a copy that
  fails there is still fatal. The exclusion is about the rows the account
  keeps and about nothing else.

## Rationale

The alternative - ignoring the failure of the copy - was rejected: it hides a
real failure. The copy exists so that the account's file can be put back, and
a copy that could not be taken is a file the restore must not overwrite. The
error is fatal where the file is really written, and it is not raised at all
where the file is not written.

The alternative - reading the attachment ids of the account in a second query,
just for the plan - was rejected: it is a second snapshot of one table, and
the two snapshots can disagree about what the account holds.

The alternative - moving the plan of the files after the rows are written -
was rejected: the copies have to be taken before anything is written, that is
what makes them a copy of the account's file and not of a half-written one.

## Consequences

- A restore that keeps the rows the account holds does not fail over a file it
  is not going to touch, whatever the disk says about copying it.
- The files of the attachments the account holds are not copied, moved back or
  deleted by the restore, and the `localPath` of the kept rows is the one the
  account had.
- The files that are really written over are still reserved, and a failure
  there still fails the restore.
- The plan of the files and the filter of the rows are made against the same
  snapshot, so they cannot disagree about what the account holds.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupImporter.kt` -
  the snapshot is read before the files are planned.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/RestoreAttachmentPlan.kt` -
  the plan, and the attachments it leaves alone.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupKeepExistingAttachmentBytesTest.kt` -
  the kept attachment is not reserved, and the file that is really written over
  still is.
- `docs/decisions/2026-12-15-a-restore-asks-which-of-the-two-accounts-wins.md` -
  the keep-existing mode itself.
- Issue #2680 - the follow-ups after the keep-existing mode was implemented.
