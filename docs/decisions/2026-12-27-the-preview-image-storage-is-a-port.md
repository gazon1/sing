---
title: 'The preview image storage is a port, and the cache owns the ownership protocol'
date: 2026-12-27
status: accepted
tags: ['link-preview', 'cache', 'filesystem', 'okio']
issue: '#4084'
---

# The preview image storage is a port, and the cache owns the ownership protocol

## Context

The link-preview cache keeps two kinds of thing: text metadata (title, image URL,
fetch time) in a DataStore, and the image bytes on disk. The bytes were reached
through an app-owned filesystem abstraction, which meant every consumer of the cache
had to supply a filesystem adapter of its own before a preview image could be
written at all.

The bytes also had no ownership protocol of their own. The cache wrote an image,
then wrote the metadata that named it, then deleted the image it replaced — three
steps with a window in between each, and no statement of what a reader may see while
the window is open.

The questions this decision answers are three:

1. Who owns the bytes — the cache, or the storage?
2. What is a published image, and may it change?
3. In which order do the steps happen, when the metadata and the filesystem are not one
   transaction?

## Idea

Split the responsibility in two, and make the order of the steps a rule rather than
an accident:

- The **storage** owns bytes: write one file, delete one file, list what is there and
  how big it is. Nothing else.
- The **cache** owns policy: which image belongs to which entry, when an image is
  evicted, what the aggregate disk budget is, and in which order the metadata and the
  filesystem are touched.

The storage ships one implementation — Okio's `FileSystem`, which is already
multiplatform and already a dependency — so a consumer supplies a directory and gets
a working image store without writing an adapter.

## Decision

`PreviewImageStorage` is the port: `write`, `delete`, `list`, `exists`, `pathOf`.
`OkioPreviewImageStorage` is its implementation, on `okio.FileSystem` and
`okio.Path`. Nothing in it knows about DataStore, about the cache, about TTL or about
eviction.

**Ids are immutable and writes are create-new.** A write under an id that already
exists is refused; it does not overwrite. An id therefore names one set of bytes for
ever, and a reader that has the id cannot have the picture change under it.

**The order is fixed, and it is the cache's to keep:**

1. write the image under a *new* id, completely, and close it;
2. publish the new id in the metadata;
3. delete the old image, best effort.

The old image is deleted only after the metadata has stopped naming it, and the new
id is published only after the bytes are whole. A crash between the steps leaves an
orphan file, never a metadata entry that names a half-written image.

**Metadata is removed before its image is deleted.** An eviction takes the ownership
away first and cleans up afterwards, so a cleanup can never take away a file that a
retained entry still owns.

**Orphans are reconciled at startup.** Files that no retained entry names are removed;
files that an entry names are kept. A cleanup that fails is logged and does not
evade the metadata: the text of a preview is worth more than its picture, and a failed
delete must not cost the user the preview.

**The picture an entry is waiting for is an address, not a file.** The bytes are
written and published in one step, so there is no file on the disk that waits for a
publication to name it, and nothing for the reconciler to tell apart from an orphan.
A publication that is rolled back keeps the address — that is what lets the picture be
fetched again — and a publication that succeeds takes it away.

**A file whose name is not a usable id is not an image of the storage.** The storage
can write, look up and delete only the ids it accepts, so a file it cannot name is
neither an orphan to clean up nor bytes against the aggregate budget.

The write is not atomic against a *reader*, and the decision does not claim it is:
there is no cross-process lock and no transaction spanning DataStore and the
filesystem. The supported model is single-process ownership, and it is stated rather
than implied.

## Rationale

The split is what makes both halves testable. The cache's policy — retention, the
budget, the eviction order, the ownership protocol — is testable with a fake
storage and no disk. The storage's behaviour — that a create-new write really
refuses, that a partial write leaves nothing behind, that a delete of a file that is
not there says so — is testable against a real filesystem, which is the only place
those claims are true.

Immutable ids and create-new writes are what make the ordering safe. If a write could
overwrite an id that is already published, the ordering would not be enough: the
replacement could land on top of the bytes a reader is still loading. With an
immutable id, the replacement is a different file, and the reader is reading a file
that will not change.

Ownership before deletion is the same argument from the other side. A cleanup that
deletes first and updates the metadata afterwards can delete a file that a retained
entry still owns — the picture vanishes from under a preview that still names it.

Keeping the budget and the eviction order in the cache rather than in the storage is
what keeps the storage from becoming a second cache manager. A storage that evicted
its own files would have its own opinion about what matters, and the two opinions
would disagree.

## Consequences

- A consumer of the library supplies an image directory (and, if it wants one, an
  `okio.FileSystem`) and nothing else: no filesystem adapter of its own.
- The cache no longer names a file system API at all; it names a port.
- The image id and the last-accessed time are part of the persisted record, and a
  record written before them decodes with a defined default rather than failing.
- Two image evictions are possible and they are different things: an image evicted
  for the aggregate byte budget leaves its text metadata alone and the card degrades
  to text-only, while an entry evicted for age or count takes both.
- The write path is now three steps rather than one, and each step has a failure
  mode that is exercised rather than hoped about.
- `OkioPreviewImageStorage` names no `java.io.File` and no Android `Context`, so it
  compiles for both supported targets from common code.
- The single-process ownership model is a documented limit, not a bug: two processes
  writing the same cache directory are not supported, and nothing in the code claims
  otherwise.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/linkpreview/PreviewImageStorage.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/linkpreview/OkioPreviewImageStorage.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/linkpreview/LinkPreviewCache.kt`
- Issue #4084 (storage), #4082 (budget), #4085 (retention)
