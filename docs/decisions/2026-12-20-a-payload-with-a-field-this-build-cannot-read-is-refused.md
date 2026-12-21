---
title: "A payload that carries a field this build cannot read is refused"
date: 2026-12-20
status: accepted
tags: [backup, protobuf, format, versioning]
supersedes: 2026-12-18-protobuf-backup-unknown-fields
---

# Context

The decision this one replaces (`2026-12-18-protobuf-backup-unknown-fields`) said
that unknown fields are not carried, and that an archive holding them is refused
**by the payload's own schema version**, before its bytes are read. Two things in
it do not hold:

- **The library does have the hook.** The record says "Wire 7.2.2 has no API for
  unknown fields at all". It does: `ProtoReader.readUnknownField(tag)` is public
  and `open`, and the generated code calls it for every field it does not know.
  What is true is that the hook *stores* the field rather than refusing it — the
  generated message keeps it in `unknownFields` — and this build does not keep
  it, because a row that carries an opaque blob is not a row.
- **The version is not a promise about the bytes.** The refusal by version holds
  for an archive that was written by a newer build and says so. It does not hold
  for an archive that says the current version and carries a field that is not in
  the current schema: the version is a number inside the bytes, and the bytes may
  say anything. Such an archive was read, the field was dropped, and the restore
  said it worked — the next export did not carry the field either.

That is what the specification forbids: FR-033 says a payload with fields this
build does not know must either be carried through the whole path or be refused
before the user's data is touched, and PR-002 says a successful import must not
destroy data quietly. The version check alone could not deliver either.

# Decision

**A payload that carries a field this build cannot read is refused, while its
bytes are read, before the rows are migrated and before a row is written.**

1. **The reader is strict.** `BackupProtobufStrictReader` reads the payload in
   place of the plain reader and refuses the field Wire cannot read. The refusal
   is `BackupPayloadError.UnknownProtobufField`, which names the field number.
2. **One reader reads the whole payload.** The rows are read by the reader that
   reads the payload, so a field this build cannot know is refused inside a row,
   inside the second row of a kind, and inside the removals as well. There is no
   path around the check.
3. **The refusal is its own case.** It is not the malformed payload and not the
   unsupported version: a report groups them apart, and the screen says that the
   archive carries something the app does not read.
4. **The version check stays.** It is the cheap refusal for an archive from the
   future, and it is checked before the bytes are read. The content check is
   what closes the hole the version check leaves.
5. **The schema does not move.** No field was added to `backup.proto` and no
   version was raised: the wire format is the same, and an archive that this
   build can read is still an archive it can read.

# Rationale

- **Fail closed.** The alternative is the one that was in the code: read the
  archive, drop what is not understood, and say that the restore worked. The
  person finds out at the next export that a field of their account is gone.
- **No new dependency and no new format.** The check is built on the reader the
  wire library already offers, and it changes neither the archive nor the
  schema. The DTOs stay rows: nothing opaque is carried through the model.
- **The cost is honest.** A person whose archive carries a field this build does
  not read is told that the archive carries something the app does not read, and
  that nothing was changed. The archive is not damaged — the app is older than
  the archive, and it says so.
- **Carrying the fields is still a separate decision.** If importing an archive
  written by a newer build into an older build becomes a real requirement, the
  strategy is worth revisiting — and the hook this decision uses is where that
  work would start. It is not a quiet extension of the DTOs.

# Consequences

- The version check is no longer the only thing standing between an archive
  from the future and a restore that drops what it cannot read; the content of
  the payload is checked too.
- An archive that says the current version and carries a field that is not in
  the current schema is refused. That is the case the version check could not
  see, and it is the case that lost data quietly.
- The unknown fields are still not carried: the rows are the rows, and the DTOs
  do not know that the wire has more kinds of field than this build reads.
- The record this one replaces said two things that are not true of the library
  in use. Its decision — unknown fields are not carried — still stands; its
  reason — the version check is enough — does not.

# Links

- `docs/decisions/2026-12-18-protobuf-backup-unknown-fields.md` — the decision
  this one replaces.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupProtobufStrictReader.kt`
  — the reader that refuses a field it cannot read.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadProtobuf.kt`
  — the payload is read by the strict reader, before it is turned into rows.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadError.kt`
  — the refusal, as a case of its own.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupPayloadProtobufTest.kt`
  — the refusal, in the payload and in the rows.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveRefusalTest.kt`
  — the refusal of an archive, with the account left alone.
- `specs/017-protobuf-backup/spec.md` — FR-033 and PR-002, which this decision
  delivers.
