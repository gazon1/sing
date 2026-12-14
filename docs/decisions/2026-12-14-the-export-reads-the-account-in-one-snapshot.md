---
title: The export reads the account in one snapshot, and refuses an archive that does not hold together
date: 2026-12-14
status: accepted
---

## Context

`BackupExporter` read the account's tables one after another, each on its own, and
only the chat transcript inside a `ReadSnapshot`. The archive was therefore a
picture of twenty moments, and the exporter's own comment said so: *"the snapshot
covers this pair and nothing else … so the archive is not one atomic picture of the
account"*.

The links are where that shows. `task_tags`, `task_dependencies` and
`project_tag_groups` carry no foreign key, and every one of them is read through a
subquery over the row it hangs off (`task_id IN (SELECT id FROM tasks …)`), so a link
is only exported when its owner exists *at the moment the link is read*. A task
created after the tasks were read and before the links were read is a task the
archive does not carry — and a link to it, which the archive does carry. The restore
writes that link as it is (`BackupImporter.applyLinks`): a row that hangs off nothing,
and nobody is told.

The same race, one table over, produced the other shape of the defect: an attachment
row read after the task it belongs to was read, an account whose link was assembled
from two moments, an archive that restores into a profile with a row pointing at
nothing.

### The inventory

The archive carries twenty collections. They are read in two shapes, and the shape
decides what a link between them can do:

| Collections | How they are read | What a link between them can be |
|---|---|---|
| `tasks`, `notes`, `projects`, `tags`, `attachments`, `attachment_annotations`, `task_reminders`, `project_reminders`, `agenda_views`, `saved_searches`, `time_entries`, `profiles`, `chat_conversations`, `chat_messages`, `tag_groups` | by the owner (`user_id`) | a link to a row of another profile, or to a row that is gone |
| `task_tags`, `task_dependencies`, `project_tag_groups`, `checklist_items` | through a subquery over the row they hang off (`task_id IN (SELECT id FROM tasks …)`) | a link whose **owner** the archive may not carry |

The second shape is the one that bites. A link row is exported when its owner exists
*at the moment the link is read*, and the owner was read at another moment — so the
link can name a row the archive does not carry. The first shape cannot: a reminder
outlives the task it belongs to by design (the DAO says so), and the archive carries
the reminder and no task, which is the account's own shape and not an inconsistency.

The files of the attachments are not rows at all, and they are read at a third
moment: after the transaction has closed, when the archive is written.

The issue that asked for the inventory is [#3490]. It asked for the contract to be
chosen and justified, not for a fix to be guessed at.

## Idea

1. **One transaction around every row the archive carries.** The archive becomes a
   picture of one moment of the account. The file copying and the writing of the
   archive stay outside it.
2. **Check the payload before publishing it.** A link whose owner is not in the
   payload means the archive was assembled from more than one moment; the export
   refuses it, and the previous archive stays where it is.
3. **Repair the links instead of refusing them.** The export drops the links that do
   not resolve and says how many it dropped.
4. **Per-table snapshots.** Each table gets its own transaction, so a slow table does
   not hold the others.
5. **Check the bytes of the attachments too.** The rows of the attachments are read
   in the snapshot and their files are copied after it, so the two can disagree.

## Decision

**Options 1 and 2 — one read transaction around the reads, and a refusal when the
payload's links do not resolve.**

The exporter reads every table of the archive inside one `ReadSnapshot.read { … }`
block. The block returns the payload; the attachment files are copied and the
archive is written after the block has closed, so no transaction spans the copying of
the account's files.

Before the archive is written, `BackupPayloadConsistency` checks the links whose
**owner** the archive must carry: the task of a task's tag, the task of a task's
dependency, the project of a project's inherited tag group. A missing owner means
the two rows were read at two moments, and the export throws
`BackupPayloadError.InconsistentSnapshot` — the export fails, and the archive that
was there before stays there, because the archive is written under a temporary name
and moved into place only when it is whole.

The far end of a link is deliberately **not** checked: the tag of a task's tag, the
group of a project's inherited tag group, the task a dependency points at. The far end
may be a row the account does not have — a tag taken out of the trash, a task of
another profile, a task that was removed while the archive was being written. The
archive cannot carry another profile's task and does not invent a row the account
does not have, so a link to such a row is inert, and the restore lands it as it is.
Checking it would fail the export of every account that holds one such link, which is
the account's own history and not the export's business.

The **bytes** of the attachment files are checked, because they are the other half
of a row: an attachment row carries the checksum and the size of the file it names,
and the restore uses them to decide whether the file it found is the file the row
describes (`RestoreAttachmentPlan.isIntact`). The row is read in the snapshot; the
file is copied after it; a file that is rewritten in between is copied with bytes
the row does not describe. The archive would then hold a row and a file that
disagree — a checksum-valid archive whose attachment is not there, and a restore that
brings the row back and leaves the file behind.

So the copy is watched: `DigestingFileSystem` hashes every byte it hands to the
archive and reports the digest when the file has been read to its end. The export
compares that digest with the checksum the row carries and throws
`BackupPayloadError.InconsistentSnapshot` when they differ. The refusal happens
while the archive is still being written, so nothing is published and the archive
that was there before stays there. The file is read once: the digest is computed
from the bytes on their way into the archive, and no attachment is ever held whole
in memory.

### What the byte check proves — and what it does not

The verdict is the row's checksum when the row has one: the checksum is the digest
of the bytes the row was written for, so a file whose bytes hash to something else
is not that file, and the identity of the bytes is **proved**.

A row without a checksum says only how many bytes its file has, and the check is
correspondingly weaker: the size is compared and the content is not. A file that
was rewritten with bytes of the same length passes the check, and the archive that
is published holds a file the row does not describe. That limit is stated, not
papered over — the size check is a check of the size.

The weaker case is not refused outright, and that is a decision with a reason: a
checksum is optional in the data. `AttachmentRepository` stores
`computeChecksum(localPath).getOrNull()`, so a row whose file could not be read
when it was written carries no checksum. Refusing every such row would refuse the
export of an account that is perfectly fine, over a product decision that has not
been made: what an account without checksums deserves is a decision about the
account, not a rule hidden in the exporter. The legacy rows are exported as they
are, and the export does not claim more about them than it can prove.

### The proof that the transaction is closed before the files are opened

The order of the export's steps is a promise, so the test that keeps it has to
witness the order and not infer it. Two events are recorded: the snapshot records
when its transaction was closed — the event is recorded *after* the delegate's
transaction has ended, because an event recorded inside the block would say that
the reads are done, which is a different thing — and the filesystem records when
the attachment's file was opened, which is where the bytes are actually asked for.
A codec that says "the copy started" has said nothing about the file.

The test fails if the file is opened while the transaction is open, and the
database under it is a real Room database with its WAL: the claim is about the
transaction the project actually opens, not about a fake's idea of one.

### A file that was not read to the end

The digest is reported when the file has been read to its end, and a source that
is closed before its end reports nothing: the digest of half a file is not the
digest of the file, and reporting it as one would make a copy that failed look
like a copy that passed. A copy that fails outright is reported by the failure
itself, which travels out of the copy unmasked.

So the export asks, after the archive has been written and before it is published:
every file the payload names was read to its end? A file that was not is a refusal
(`BackupPayloadError.InconsistentSnapshot`), and the archive that was there
before stays there. The temporary file is deleted on every path — the failure and
the cancellation alike, the cleanup running in `NonCancellable` so that the
cancellation does not cut short the deletion that is handling it.

## Rationale

Option 1 is cheap in the only currency that matters here. The database is in WAL mode,
so a reader does not block a writer, and the transaction spans the reads of twenty
tables — milliseconds of SQLite, not the copying of the account's files. Option 4
buys nothing for that: the cost of a transaction is the time it is held, and the
transaction is held for the reads either way.

The WAL claim is not an assumption: the tests write to the account from a *second*
connection while the export's read transaction is open — the write is placed
between two reads — and the write lands. A reader that held the database against
the writer would have deadlocked the test instead. The transaction's cost is
therefore the reads and nothing else, and the copying of the files — the part that
can take seconds on a slow disk — happens with no transaction open.

Option 2 is what makes the contract checkable. The snapshot is a promise about the
reads; the check is the proof that the promise was kept, and it is the belt to the
snapshot's braces: a future `ReadSnapshot` that does not isolate (the test fake does
exactly that) produces an archive the export refuses instead of one it publishes.
Refusing is the visible answer: the export fails, the person is told which link does
not resolve, and the previous archive is still a backup.

Option 3 was rejected because a silent repair is a decision about the account's
content that nobody asked for. Dropping a link loses the tag a task had; the account
does not know that, and the next archive does not carry it either, so the loss is
permanent and invisible. A refusal costs one export and keeps the last good backup.

The refusal is also the cheaper failure for the *user*: a broken archive that is
published is a backup that restores into a profile with dangling rows, and the person
only finds out when they need the backup. A refused export is a person who sees
"export failed" while the old backup is still there.

## Consequences

- The exporter reads the account in one snapshot, and the transcript's snapshot — the
  one that existed before — is now the snapshot of the whole account. The transcript's
  own semantics (the two tables read together) are unchanged.
- The read transaction spans the reads only. The copying of the attachment files and
  the writing of the archive happen after it, so a slow disk does not hold the
  account's state.
- An archive whose links do not resolve is not published. The failure is
  `BackupPayloadError.InconsistentSnapshot`, which names the links that do not
  resolve. The refusal is a failure of its own: `backupFailure` maps it to the
  code `backup.inconsistent_snapshot` and to a sentence that says what happened
  without naming the rows and the checks that failed — not to the generic
  fallback that says only "something else went wrong".
- An archive whose attachment bytes are not the bytes their rows describe is not
  published either, and the failure is the same one. Where the destination is a
  document (`content://`), the archive is staged in the app's own storage and
  checked there, so a refusal never opens the document at all: the document the
  export was given is a new one, and the document that was there before is not
  touched. The publication into a document is **not** atomic — a provider decides
  what its write means — and the export does not claim that it is. See
  `2026-12-14-the-export-stages-the-archive-before-it-publishes-it-to-a-document`.
- The importer's validation is unchanged and is not weakened: the exporter refuses to
  write an archive the importer would have to repair silently.
- The export's cost is one transaction it did not have before. The measurement that
  matters — the export's wall clock on a real account — is not taken here; the
  transaction holds the reads, and the reads are a fraction of the export.

## Links

- #3490 — the issue this implements: the consistency contract of the export.
- `2026-10-06-a-profile-is-owned-and-an-erase-resolves-its-ids-first` — the ownership
  scoping of the reads the snapshot covers.
- `docs/architecture/backup.md` — where the archive's parts and its failures live.
- `ReadSnapshot` — the port, and what its transaction does and does not promise.
