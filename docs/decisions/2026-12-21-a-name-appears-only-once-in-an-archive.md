---
title: "A name appears only once in an archive"
date: 2026-12-21
status: accepted
tags: [backup, format, container, versioning]
---

# Context

There are two decoders of a backup archive — the desktop's and the phone's — and
both of them walked the zip of an archive into three collections: the manifest,
the payload entries and the attachments. Each collection was a map, and each
entry was put into it by its name:

```kotlin
payloadEntries[entry.name] = data
```

A map holds one value per name, so an archive that carried the same name twice
was read as an archive that carried it once: the second entry overwrote the
first, and the decoder never learned that there had been two.

That is not a hypothetical. The zip format allows the same name twice, and an
archive that carries it is ambiguous in the plainest sense: the name says which
file it is, and two files under one name do not say which of the two it is.
Which one the decoder kept was decided by the order the entries happened to be
in — and the order is not something the manifest says anything about.

The layer above the decoder could not catch it either. The check for an
ambiguous payload looks at how many *different* names the archive carries, and
an archive with one name twice carries one name: the check saw nothing wrong
with it, and the archive went on down the pipeline as an ordinary one.

The archives this app writes never carry a name twice: the writer refuses one
(`ZipOutputStream` raises on a repeated name). So the case was reachable only
through an archive from somewhere else — which is exactly where the decoder
must not guess.

# Decision

**A name may appear at most once in an archive. An archive that breaks the rule
is refused while it is read.**

1. **The rule is about the archive, not about the entries the decoder knows.**
   It holds for `manifest.json`, for `payload.json` and `payload.pb`, for the
   attachments and for a name the decoder does not read at all. A name that
   appears twice says the same thing twice, whatever is behind it.
2. **The name is checked while the archive is walked.** The second entry under
   a name that is already there stops the reading there — before the entry is
   put into a collection, before the payload is decoded, before the rows are
   migrated and before a row of them is written. A map of the entries cannot
   carry the rule: by the time the map is built, the second entry has already
   overwritten the first.
3. **The refusal is its own case.** `BackupPayloadError.DuplicateZipEntry`,
   with the name in it, and its own code and its own sentence for the person:
   "That archive carries the same file twice — nothing was changed". It is not
   the damaged payload and not the ambiguous payload: it is the container that
   says the same thing twice.
4. **Both decoders do it.** There are two copies of the decoder, and the one
   that runs on the phone is the one the archives come from. The two copies
   were changed together and each has a test of its own.
5. **Nothing else moved.** The format of the archive, the names of its entries,
   the routing of the payload, the schema and the versions are as they were.
   The rule is a rule about what the reader accepts, not a change of what the
   writer writes: an archive this app writes cannot break it.

# Rationale

- **Fail closed.** The alternative was the one that was in the code: read the
  archive, keep whichever entry came last, and say the restore worked. The
  person finds out that a file of their archive was never restored, and that
  the next export does not carry it either.
- **The refusal is cheap.** The name is known before the entry is read, so the
  second copy of an entry costs nothing to notice — and the archive is
  abandoned before its payload is decoded, which is the expensive part.
- **A rule about the archive, not about a list of known names.** A rule that
  named the entries the decoder knows would be a rule with a hole in it: a name
  the decoder does not read could still appear twice, and the archive would say
  the same thing twice about something nobody checks. The rule is one sentence
  and it has no hole.
- **It is not the ambiguous payload.** `AmbiguousPayloadEntries` is about two
  *different* names that both claim to be the payload, and it is the routing's
  refusal: it belongs to the layer that reads the manifest. This one is about
  one name that appears twice, and it is the container's refusal: it belongs to
  the layer that walks the zip.

# Consequences

- An archive that carries a name twice is refused, and the account is left
  exactly as it was found — the rows and the files of the attachments alike.
- The archives this app writes are not affected: the writer cannot write a
  repeated name, and the reader reads the archives of the container versions 1
  and 2 exactly as it read them before.
- The reader of an archive from somewhere else is now a reader that says what
  is wrong with it, instead of a reader that quietly picks a half of it.
- The check is cheap and it is early: the name is known before the entry is
  read, and the refusal comes before the payload is decoded.

# Links

- `shared/src/jvmMain/kotlin/com/singularity/todo/core/backup/JvmBackupCodec.kt`
  — the desktop's decoder.
- `shared/src/androidMain/kotlin/com/singularity/todo/core/backup/AndroidBackupCodec.kt`
  — the phone's decoder.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadError.kt`
  — the refusal, as a case of its own.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupCodecContractTest.kt`
  — the refusal, at the contract of the codec.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupContainerLayoutTest.kt`
  — the refusal through the importer, with the account of the user left alone.
- `shared/src/androidHostTest/kotlin/com/singularity/todo/core/backup/AndroidBackupCodecDuplicateEntryTest.kt`
  — the same rule on the phone's decoder.
- `specs/017-protobuf-backup/contracts/backup-archive-format.md` — the rule, in
  the contract of the archive.
- `specs/017-protobuf-backup/spec.md` — FR-046, which this decision delivers.
