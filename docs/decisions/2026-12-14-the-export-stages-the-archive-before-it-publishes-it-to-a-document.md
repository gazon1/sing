---
title: The export stages the archive before it publishes it to a document
date: 2026-12-14
status: accepted
---

## Context

The export writes to two kinds of destination, and only one of them had a promise.

A **file** in the app's own backup directory is written under a temporary sibling
and moved over the destination once it is whole. A failed export — a disk that
fills up, an attachment that is not on the disk — leaves the previous archive
exactly where it was, and leaves no half-written archive behind. That matters more
than it looks: the backup directory is scanned for `.zip` files, and the newest one
is what the next scheduled push uploads as the person's backup.

A **document** (`content://`) in somebody else's provider had no such promise. A
document has no sibling to write a temporary file next to and no rename to make,
so the archive was written straight into the document. Two things followed from
that, and both were wrong:

- A copy that died half way left half an archive in the document. The document
  looks exactly like a backup to a file browser.
- A **refusal** left the document incomplete. The export refuses an archive whose
  attachment bytes are not the bytes its row names, and refuses an archive whose
  attachment was not read to its end — and both refusals happened while the
  archive was being written into the document. The document the person was going
  to keep was left holding a truncated archive, and the export had failed on top
  of it.

The document was also written *over* whatever the URI pointed at. The picker that
asks where the archive goes is the system **create-document** flow
(`ACTION_CREATE_DOCUMENT`, through FileKit's file saver), and the system makes a
new document for it — a name that is taken becomes another document rather than a
replacement. But the export was handed a URI and wrote into it, and a URI does not
prove that the document behind it is the one the flow just created. The guarantee
that no existing document is overwritten lived entirely in the picker, and nowhere
else.

## Idea

1. **Stage the archive, then publish it.** For a document destination, build the
   complete archive in the app's own storage, verify it there, and only then copy
   it into the document.
2. **Publish into a new document only.** Refuse a destination that already holds
   bytes, and never write into an existing document.
3. **Take the partial document away when the provider allows it.** A copy that
   failed leaves a half-written document; the provider may let it be deleted, and
   then it goes. Where it does not, the export does not promise a cleanup.
4. **Leave the file destination alone.** It already has the promise it needs.

## Decision

**Options 1, 2 and 3 — the archive is staged in the app's own storage and published
into a document that is new.**

For a document destination the export now:

1. builds the archive in a uniquely named file inside the app's own storage,
   where the attachment digests are verified and where a file that was not read
   to its end is refused — **before** the document is opened at all;
2. asks the provider whether the destination already holds bytes — the size it
   reports, and the bytes the document yields — and refuses it if it does
   (`BackupStorageError.DestinationNotEmpty`). The question is asked just before
   the publication: until then the document is not touched at all, and the answer
   is fresh — the document may have been filled by somebody else while the
   archive was being built;
3. copies the staged archive into the document in pieces, through
   `FileSystem.openRead` and `FileSystem.openWrite`, so neither the archive nor an
   attachment is ever whole in memory — and treats the **close** of that stream as
   part of the copy: the last piece of the archive is still in the provider's
   buffer until the stream is closed, so a close that failed is a failure of the
   export, not a detail to be swallowed. The copy is **cancellable**: the
   cancellation is checked between two pieces and once more after the last
   write, so a cancelled export does not go on writing an archive into a
   document nobody is waiting for anymore, and a cancelled copy is not a
   publication — the document is taken away, and the cancellation is what the
   export reports;
4. deletes the staged file on every path — the success, the failure and the
   cancellation alike, the cleanup running in `NonCancellable`;
5. deletes the half-written document when the copy failed — or when the close
   that makes the bytes real failed — and the provider lets it be deleted, and
   keeps the original failure when the cleanup fails. A document the export never
   opened is not deleted: the export does not know whether it made that document
   or found it there.

The file destination keeps what it had: a temporary sibling, a move over the
destination once the archive is whole, and the temporary file deleted on every
path.

### What is claimed, and what is not

- **A file destination:** atomic replacement. The destination is the old archive
  or the new one, never half of each other.
- **A document destination:** the archive is whole, and checked, before the
  document is opened for writing. The copy into the document is **not** atomic —
  a provider decides what its write means, and a copy that dies half way can
  leave half an archive in the document. The export does not claim otherwise.
- **No existing document is overwritten.** The publication only ever writes into a
  document that was empty when the check was made — the check happens
  immediately before the publication, so the answer is the fresh one. The
  document that was there before is read once — to ask whether it holds bytes —
  and never written.

### The limits, stated rather than papered over

- **The evidence is the size the provider reports and the bytes the document
  yields.** One is not enough: a provider that does not report a size answers 0
  for a document it knows nothing about, and 0 is what an empty document answers
  too. The export opens a document for writing with a truncating mode, so a
  document whose size the provider did not report is asked for its bytes — a
  document that yields a byte holds bytes and is refused. The asking reads the
  document, never writes it, and happens after the archive is whole.
- **An empty document is the limit of the platform.** A provider does not tell a
  document that was just created from a document that was there before and happened
  to be empty. What makes the document new is the flow that made it — the
  create-document dialog — and the emptiness check is the second line of defence, not
  the first.
- **A provider that will not let the document be read cannot be asked.** A
  provider that neither reports a size nor lets the document be read gives the
  export no evidence at all; the document then comes from the create-document flow,
  and that is where it is new. This is the hole in the check, and it is named
  here rather than hidden: such a document is treated as empty and is opened for
  writing with a truncating mode, so it **is** truncated. Failing closed instead
  would break every provider that cannot hand out an empty document for reading,
  and an export that always fails is not an export.
- **The cleanup is a request, not a promise.** `ContentResolver.delete` is what
  takes a document away, and a provider that refuses the deletion leaves the
  half-written document where it is. The export still fails with the failure that
  actually happened: a cleanup that fails never replaces the reason the export
  failed.
- **The archive is written twice.** The staging costs one extra copy of the
  archive on the device's own storage, and the staged file is deleted as soon as
  the copy is over.

## Rationale

Option 1 is the whole point: the refusals that this PR added — an attachment whose
bytes are not the ones its row names, a file that was not read to its end — happen
while the archive is being written. Writing that archive into the document meant
that a refusal damaged the document. Staging moves the refusals into a place the
export owns and deletes, so the document is opened only for an archive that is
already whole and already checked. The same staging is what makes the previous
document safe: the export writes into a new document, and the old one is not
touched even when everything else fails.

Option 2 is where the "new document" promise becomes the export's own instead of
the picker's. The picker does make a new document, and it keeps doing so — but a
URI alone proves nothing, and the export is the thing that writes bytes into
somebody else's provider. Asking the provider whether the document already holds
bytes is the only evidence available at that boundary, and it is honest evidence:
when the provider answers, the answer is about the document, not about the URI.

Option 3 is the difference between a failed export and a mess. The document was
new, the copy failed, and the document now holds half an archive that looks like a
backup. A provider that lets it be deleted gets it deleted. A provider that does
not keeps it, and the export says nothing it cannot prove — it fails with the
failure of the copy, and the leftover document is the provider's business, not a
promise the export broke.

The file destination was left alone deliberately. It already has the strongest
promise available — a rename — and changing it would buy nothing.

## Consequences

- A document destination is written twice: once into the app's own storage, once
  into the document. The staged file is deleted right after the publication, on
  every path.
- A refusal — an inconsistent payload, an attachment whose bytes are not the
  ones its row names, an attachment that was not read to its end — never opens the
  document. The document holds no byte of the refused archive.
- A destination that already holds bytes is refused. The person is told to save
  under a new name; the export does not fall back to overwriting it.
- The publication into a document is not atomic, and the export says so.
- A provider that does not support deleting a document leaves a half-written
  document behind after a failed publication. This is a platform limit, not a
  promise the export breaks.
- The file destination is unchanged: a temporary sibling, an atomic move, and no
  litter afterwards.
- The change that follows the snapshot is still written only for a destination
  inside the backup directory. A document destination is not a member of the
  app-local chain, and the staged file is never mistaken for one.

## Links

- `2026-12-14-the-export-reads-the-account-in-one-snapshot` — the refusals whose
  staging this decision protects.
- `docs/architecture/backup.md` — where the archive's parts and its failures live.
- PR #3537 — the snapshot work this decision completes.
