---
title: "Backup import: the manifest is checked against the payload, and a dangling link is resolved"
date: 2026-12-18
status: accepted
tags: [backup, format, restore]
---

# Context

Two rules of the specification of the Protobuf backup (`specs/017-protobuf-backup`)
did not match what the code does, and both are about the moment between
"the archive is read" and "the first row is written".

**The counts of the manifest.** FR-008 says the manifest's counts must match the
rows the payload holds. The manifest says how many tasks, notes and tags the
archive carries, and the payload *is* those rows — a manifest that counts seven
tasks and carries one does not hold together. The implementation never compared
them: the counts were written and never read back.

**A link to a row the archive does not carry.** The plan's table of refusals
said that such a link is refused. The implementation does something else, and
has done so for a long time: every reference is *resolved* against the rows the
restore is going to write (`BackupReferences.kt`) — an own pointer is cleared, a
join row is not written. `BackupDanglingReferenceTest` holds that behaviour
down.

The two rules also sit differently in the pipeline. The counts can only be
compared once the payload is decoded — and the payload can only be decoded
after the version and the checksum have been checked. So the counts belong
after the decoding and before the transaction, and nowhere else.

# Decision

1. **The manifest's counts are compared with the rows the payload holds.** The
   comparison happens after the decoding and the migration and before the first
   write (`BackupDomain.validateCounts`, called from `BackupImporter.import`). A
   disagreement is refused as `BackupPayloadError.ManifestCountsMismatch`, and
   the refusal names every kind that disagrees and both numbers:
   *tasks: the manifest says 7, the payload holds 1*.
2. **A reference that names a row the restore will not write is resolved, not
   refused.** An own pointer is cleared, a join row is not written, a child row
   is not written. The rule is one rule in one place (`BackupReferences.kt`),
   with the decision for each kind of reference written next to it.
3. **The export refuses an archive whose link has no owner.** A link whose
   *owner* — the task of a task's tag, the project of an inherited tag group —
   is not in the archive means the rows were read in two different moments, and
   the export refuses (`BackupPayloadError.InconsistentSnapshot`). The archive
   is not written, and the previous archive stays where it was.

# Rationale

- **A count that is never checked is a promise that is never kept.** The
  manifest's counts are what the screen compares the restored account against,
  and what a person checks by hand after a restore. A manifest that lies about
  them turns that comparison into noise.
- **The far end of a link may be a state of the account, not a defect of the
  archive.** A tag that was removed from the trash, a task of another profile, a
  task deleted while the archive was being written — the archive cannot carry
  such a row and does not invent one. Refusing the archive would refuse the
  export of an ordinary account.
- **Refusing would break the archives people already have.** The legacy JSON
  archives carry exactly such links, and SC-001 requires them to restore. A
  refusal would make the old backups unrestorable — the opposite of what the
  change was for.
- **Resolving loses nothing quietly.** The row that owned the link is restored
  all the same; it comes back on its own instead of as the child of a row that
  was never written. The link is gone, the row is not.

# Consequences

- The table of refusals in `specs/017-protobuf-backup/plan.md` and the wording
  of task T043 in `specs/017-protobuf-backup/tasks.md` are corrected: a link to
  a row the archive does not carry is resolved on import, and it is the export
  that refuses such a snapshot.
- `BackupPayloadError` gains one case (`ManifestCountsMismatch`) and the
  feature layer gains the code and the sentence that goes with it
  (`backup.manifest_counts_mismatch`). Every refusal of the payload layer now
  has its own code and its own sentence — none of them is the generic
  "the import failed".
- A legacy JSON archive whose manifest counts do not match its rows is now
  refused. That is the intended consequence of FR-008, and it is the one case
  where an old archive may stop restoring — which is why the check counts only
  the rows the payload really holds, and names them when it refuses.
- The import order is now one list: container → manifest (versions, app name,
  checksum) → encoding and payload version → decoding → migration → counts →
  the transaction. Nothing that can refuse an archive runs after the first
  write.

# Links

- `docs/decisions/2026-12-18-protobuf-backup-payload.md` — the format decision
  this one belongs to.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupDomain.kt` —
  `validateCounts`.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupReferences.kt` —
  the rule every reference is resolved against.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadConsistency.kt` —
  what the export checks before it writes an archive.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupDanglingReferenceTest.kt` —
  the resolution, end to end.
- `specs/017-protobuf-backup/` — the specification and the plan of this change.
