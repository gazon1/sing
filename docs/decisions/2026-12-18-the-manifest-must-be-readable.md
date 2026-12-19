---
title: "The manifest must be readable and must not declare what the format has no place for"
date: 2026-12-18
status: superseded
superseded-by: 2026-12-19-the-manifest-and-the-payload-must-agree-on-the-shape
tags: [backup, protobuf, format, restore, manifest]
---

> **Superseded (2026-12-19).** The third point of this decision — the two schema
> numbers are not compared with each other — rested on a reading of the format
> that the code does not bear out: the manifest's `schemaVersion` and the
> payload's `schema_version` are the same number in the same numbering system
> (the shape of a row), and they are compared now. The first two points stand
> and are carried over: a manifest that cannot be read is a malformed manifest,
> and a JSON manifest that declares a shape of the payload is refused. The
> decision that replaced this one:
> `docs/decisions/2026-12-19-the-manifest-and-the-payload-must-agree-on-the-shape.md`.

# Context

The manifest is the description of the archive: the versions, the encoding,
the counts, the checksum. The payload is the rows. The specification of the
Protobuf backup says that the two must agree, and two of the ways the
manifest can be wrong were not checked by the code.

**A manifest that cannot be read.** FR-039 says that every refusal must be
addressable: the reason is named in the result of the restore, and not
reduced to "the import failed". A manifest that is not JSON is the first
thing the reader meets, and the failure of the JSON library was allowed out
of the backup layer: the person was told the code of a generic failure and a
parser's message, and the report grouped the failure under
`backup.restore_failed`.

**The shape of a JSON payload.** FR-007 says that a JSON payload declares no
shape of its own: the shape of its rows is the manifest's own
`schemaVersion`. The reader accepted a manifest that declared a second
number for it, as long as the number happened to agree with the first — a
manifest that says something the format has no place for.

Both are the same defect in two places: the manifest and the payload are
checked against each other in two places — the counts and the checksum — and
everywhere else the manifest is taken on trust.

**What is *not* checked.** The manifest's `schemaVersion` and the payload's own
`schemaVersion` are two different numbers in two different numbering systems:
the manifest's is the shape of a row as JSON carries it
(`BackupFormat.json_schema_version`), the payload's is the shape of the wire
(`BackupFormat.protobuf_schema_version`). Comparing them would refuse every
archive in existence, and the two are not even the same kind of fact for a
JSON archive: there the payload's number is the reader's own routing number,
not a statement about the rows.

# Decision

**The manifest is compared with the payload it describes, and a manifest that
cannot be read is a refusal of the backup layer.**

1. **A manifest that cannot be read is refused as a malformed manifest.**
   The failure of the JSON library is caught where the manifest is read and is
   named `BackupPayloadError.MalformedManifest`, with the library's failure
   kept as its cause. The person is told that the manifest cannot be read; the
   report groups the failure under the backup's own code
   (`backup.malformed_manifest`) and not under the code of a generic failure.
2. **A JSON manifest declares no shape of the payload.** A manifest whose
   `payloadSchemaVersion` is not zero is refused as a malformed manifest,
   before a byte of the payload is read. A JSON payload has no wire format of
   its own, so a number for it says something the format has no place for.
3. **The two schema numbers are not compared with each other.** The manifest's
   `schemaVersion` says the shape of a row, the payload's `schemaVersion` says
   the shape of the wire. They are different numbering systems, so there is
   nothing to compare; the manifest's number is checked against the versions
   this build supports, and the payload's number is checked against the
   payload schema version this build reads.

# Rationale

- **The manifest is the only description the archive has.** A person who
  restores an archive reads the manifest to learn what the archive is. If the
  manifest can disagree with the payload, the description is a decoration:
  the numbers in it mean nothing.
- **A refusal that is not named is a refusal the person cannot act on.**
  FR-039 exists for the case where the archive is refused: the person has to
  learn that the archive is damaged, and not that the app failed. The mapping
  of the payload layer already gives every refusal its own code and its own
  sentence; a manifest that fails to parse was the one refusal that had
  neither.
- **The stricter reading of FR-007 is the one that costs nothing.** A JSON
  manifest that declares a payload schema version cannot come from this
  project's writer: the field appeared with the Protobuf rollout, and the
  writer has never put a number there for a JSON payload. Refusing it costs
  no archive anybody holds.

# Consequences

- `BackupPayloadError.MalformedManifest` takes the failure that broke it as
  its cause, so the report keeps the details of what the bytes were.
- A JSON archive whose manifest declares a payload schema version is refused
  now. No archive written by this project is affected: the writer writes zero
  there for a JSON payload.
- The import order is now one list: container → manifest (read, versions, app
  name, checksum) → encoding and payload version → decoding → migration →
  counts → the transaction.

# Links

- `docs/decisions/2026-12-18-protobuf-backup-import-checks.md` — the counts
  and the links: the other half of "the manifest is checked against the
  payload".
- `docs/decisions/2026-12-18-protobuf-backup-payload.md` — the rollout: the
  manifest says which encoding it is written in.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupImporter.kt` —
  the manifest is read here.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadReader.kt` —
  the reader that routes by the manifest.
- `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt` —
  the two refusals, end to end.
- `specs/017-protobuf-backup/` — the specification and the plan of this change.
