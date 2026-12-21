---
title: "The manifest and the payload must agree about the shape of the rows"
date: 2026-12-19
status: accepted
tags: [backup, protobuf, format, restore, manifest]
supersedes: 2026-12-18-the-manifest-must-be-readable
---

# Context

The manifest of an archive describes the archive: the versions, the encoding,
the counts, the checksum. The payload is the rows. The specification of the
Protobuf backup says that the two have to agree, and two of the ways they can
disagree were checked: the counts against the rows, and the checksum against
the bytes.

One way was not, and it was left out on purpose. The decision of 2026-12-18
("The manifest must be readable and must not declare what the format has no
place for") wrote it down in the section *What is not checked*:

> The manifest's `schemaVersion` and the payload's own `schemaVersion` are two
> different numbers in two different numbering systems: the manifest's is the
> shape of a row as JSON carries it (`BackupFormat.json_schema_version`), the
> payload's is the shape of the wire (`BackupFormat.protobuf_schema_version`).
> Comparing them would refuse every archive in existence.

The ground of that decision does not hold, and the code says so. The two
numbers the format has are these:

- the **shape of a row** — `BackupFormat.json_schema_version` (9). The
  manifest names it in `schemaVersion`, the Protobuf payload names it in
  `schema_version`, and the JSON payload names it in its own `schemaVersion`.
- the **shape of the wire** — `BackupFormat.protobuf_schema_version` (1). The
  manifest names it in `payloadSchemaVersion`, and the Protobuf payload names
  it in `payload_schema_version`.

The manifest's `schemaVersion` and the payload's `schema_version` are the same
fact in the same numbering system: the shape of a row. They are compared
neither by the manifest nor by the payload, and the archives that were written
before the Protobuf payload existed carried the same number in both places —
the writer of the day wrote one number into the manifest and the same number
into the payload.

So an archive can be assembled whose manifest says the rows are of shape 8 and
whose payload says they are of shape 9, and nothing refuses it: the manifest's
number is checked against the versions this build supports, the payload's
number is checked against the wire version this build reads, and the two are
never compared with each other. The archive restores, and its metadata
contradicts its content.

**What this decision keeps.** The two refusals of 2026-12-18 stand: a manifest
that cannot be read is a malformed manifest, and a JSON manifest that declares
a shape of the payload is refused. What changes is the third point — the two
row-shape numbers *are* compared, and an archive whose two numbers differ is
refused.

# Decision

**The manifest and the payload have to say the same thing about the shape of
the rows, and an archive whose two numbers differ is refused.**

1. **The comparison is one check, in one place.** It happens in
   `BackupPayloadReader.decode`, after the payload is decoded and before it is
   returned — so before the migrations, before the counts, and before the
   transaction. The two encodings say the same fact in two vocabularies, and
   a check that each of them had its own would be a check that could be had by
   one encoding and forgotten by the other.
2. **The refusal is its own.** `BackupPayloadError.SchemaVersionMismatch` names
   the manifest's number and the payload's number, and it is mapped to its own
   code (`backup.schema_version_mismatch`) and its own sentence: a damaged
   archive and an unsupported version are two different things, and the person
   restoring has to be able to tell them apart.
3. **Neither number is taken on trust, and neither is fixed up.** Which of the
   two is the right one is not something the reader can know: the reader cannot
   tell whether the manifest was written by a build that knew what it was
   describing. So the archive is refused, whichever way round the disagreement
   goes, and no number is repaired on the way in.
4. **The wire version keeps its own check.** The shape of the wire
   (`payload_schema_version`) is a different fact and is still compared with the
   version this build reads, on both sides: in the manifest and in the payload.
   Nothing about the row shape is compared with the wire shape, and the two
   numbers are never confused with each other.

# Rationale

- **A manifest that can disagree with the payload is a decoration.** The
  manifest is the only description an archive has. A person who restores an
  archive reads the manifest to learn what the archive is; if the manifest can
  contradict the rows it describes, the numbers in it mean nothing.
- **The two numbers are the same fact, and reading them as two was the
  mistake.** The decision of 2026-12-18 compared the manifest's row shape with
  the payload's wire shape and concluded that there was nothing to compare.
  The format has two numbers, and the manifest and the payload name the *same*
  one of them: the shape of a row. The other one — the shape of the wire — has
  its own field on both sides and its own check, and it is not what the row
  shape is compared with.
- **The refusal is cheap and the silence is not.** A check that costs one
  comparison costs no archive that anybody holds: every archive this project
  wrote carried one number in two places, and the two places agreed. An
  archive that does not hold together is refused — and it is refused before
  the first row of it is written, so the account is left exactly as it was
  found.
- **The old archives are not the cost.** The archives written before the
  Protobuf payload existed are the ones this comparison has to leave alone,
  and it does: their manifest and their payload carry the same number, and the
  migration that follows reads the rows of the version the payload names. A
  fixture that says one thing in the manifest and another in the payload is not
  a legacy archive — it is an archive that does not hold together, and it is
  refused like one.

# Consequences

- `BackupPayloadError.SchemaVersionMismatch` is a new refusal of the payload
  layer, with its own code and its own sentence in `BackupFailure`.
- An archive whose manifest and payload disagree about the shape of the rows
  is refused before the migrations and before the first write. The account is
  left as it was found, and the file compensation of a failed restore is
  untouched by this check.
- The `.delta` chain is not touched: a change carries its own payload and its
  own version, and the chain has no manifest of its own to compare them with.
- The floor under the old archives does not move: the JSON reader still reads
  everything it read before, and `MIN_SUPPORTED_SCHEMA_VERSION` is not raised.
- The decision of 2026-12-18 is superseded in its third point only. Its first
  two refusals — an unreadable manifest, and a JSON manifest that declares a
  shape of the payload — are carried over unchanged and are stated here again
  so that one record carries the whole rule.

# Links

- `docs/decisions/2026-12-18-the-manifest-must-be-readable.md` — the decision
  this one supersedes.
- `docs/decisions/2026-12-18-the-backup-versions-are-named-for-their-format.md`
  — the two numbers and what each of them is.
- `docs/decisions/2026-12-18-protobuf-backup-import-checks.md` — the counts and
  the links: the other half of "the manifest is checked against the payload".
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadReader.kt`
  — the one place the two numbers are compared.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadError.kt`
  — the refusal.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`
  — the refusals, end to end, for both encodings.
- `specs/017-protobuf-backup/` — the specification and the plan of this change.
