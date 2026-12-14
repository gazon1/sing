---
title: "Attachment cleanup outbox"
date: 2026-12-14
status: accepted
tags: ["core-database", "attachments", "profile-reset"]
issue: "#3527"
---

# Attachment cleanup outbox

## Context

The profile reset collects attachment paths while their rows still exist, deletes
the rows in the same Room transaction, and deletes the files only after that
transaction commits. A filesystem failure, a process death, or a path reused by
a newly created attachment left the cleanup work unrecoverable: the rows were
gone, so a later reset could not rediscover the path.

## Idea

Treat attachment cleanup as a separate post-commit phase with an explicit
success/failure contract. Persist the exact paths in a small Room outbox, and
make cleanup idempotent and ownership-safe.

## Decision

Add a device-local `attachment_cleanup` table with one row per attachment path
selected for deletion. The path is the primary key: an attachment id can be
reused for a different path while an older cleanup is still pending, and keying
the job by id would let the newer job overwrite the only record of the old path.
Insert those paths in the same Room transaction that deletes the attachment
rows. After commit, process the outbox:

- if a live attachment row now owns the path, acknowledge the outbox row
  without deleting the file;
- otherwise delete the file, and acknowledge the outbox row only on success
  or confirmed absence;
- retain the outbox row on failure.

The outbox is not profile-scoped, excluded from backup/archive content, and
is rolled back with the reset transaction.

## Rationale

Files cannot be deleted before the reset transaction commits: a rollback must
not take bytes away from a profile that still has its rows. The path alone is
not a stable identity after the row is gone, so the outbox records the
attachment id and path. Checking for a live row with the same path prevents a
new attachment from being mistaken for a deleted one.

## Consequences

- A failed attachment delete leaves the file and the outbox row for a later
  reset to finish.
- A reused path is not deleted, and its outbox row is acknowledged.
- A rollback leaves no outbox row and no file deleted.
- The Room schema gains version 58 and the `attachment_cleanup` table.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/application/profile/ProfileContentResetCoordinator.kt`
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/attachments/AttachmentCleanupEntity.kt`
- `core-database/src/commonMain/kotlin/com/singularity/todo/core/attachments/AttachmentCleanupDao.kt`
- `docs/architecture/wipe-inventory.md`
- `docs/architecture/backup.md`
