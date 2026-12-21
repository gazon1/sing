---
title: "Protobuf backup payload: versioned, independent from sync and Room"
date: 2026-12-18
status: superseded
superseded-by: 2026-12-18-protobuf-backup-unknown-fields
tags: [backup, protobuf, format, versioning]
---

# Context

The backup payload was JSON: the rows of the account written with
kotlinx.serialization, inside the ZIP container, with the manifest saying which
schema version the rows have.

JSON says what every field is, and it says it again in every row of every kind.
For an account with thousands of tasks the same few dozen field names are
repeated thousands of times, and the archive is several times bigger than the
data in it. A binary format says each field once, in the schema, and then says
only the values.

Two things must not change while that happens:

- the **container**: the ZIP layout, the encryption, the sealing, the checksum
  and the chain of deltas are the safeguards the archive has, and they are not
  about the format of the payload inside;
- the **ability to read what is already written**: every archive a person has
  today is JSON, and a build that cannot restore it takes the person's backup
  away from them.

The payload format also has to be a thing of its own. The sync protocol and
the Room schema move for their own reasons, and the payload must not move
because one of them moved.

# Decision

## The payload has a format of its own

Two numbers, with two jobs:

- `BackupFormat.json_schema_version` (9) — what a row looks like. It is the number
  the JSON payload carries and the number the migrations move;
- `BackupFormat.protobuf_schema_version` (1) — what the wire format of the
  payload looks like. It is the number the Protobuf payload carries.

A reader is chosen by the number that belongs to the format it reads. A
payload of a version this build does not read is refused, never read as if it
were the current one.

## The manifest says how the payload is encoded

`BackupManifest` gains two fields:

- `payloadEncoding` — `"json"` or `"protobuf"`;
- `payloadSchemaVersion` — the version of the wire format, or zero when the
  payload declares none (a JSON payload's shape is the manifest's own
  `schemaVersion`).

The reader is routed by that name and by nothing else. It never looks at the
bytes to decide how to read them: an archive that says one thing and carries
another does not hold together, and it is refused rather than read as one of
the two. A manifest that says nothing is a legacy manifest, and a legacy
payload is JSON.

The container is untouched: the payload still lives in the entry named
`payload.json`, the checksum is still SHA-256 over the payload bytes, and the
archive is still encrypted and sealed exactly as before.

## The schema is a file, and the numbers in it do not move

`shared/src/commonMain/proto/backup.proto` is the schema, and Wire generates
the Kotlin from it. Field numbers are the ones in that file and they do not
move: a number that is given up is `reserved`, so the number cannot be given
to another field later. Every scalar has presence, so a row's null is an
absent field and a row's default is a field that is there and says the
default.

Wire is used rather than kotlinx-serialization-protobuf: kotlinx-serialization
derives the numbers from the declaration order of the properties, so a
property that is reordered renumbers the format under the user's feet. A
schema that is a file says its own numbers.

The values that are named — a priority, a workflow state, a chat role — travel
as **strings**, not as Protobuf enums. A Protobuf enum is a number, and a
number this build does not know is a value it cannot read: the row comes back
with the default, and the archive has quietly said something else. A string
travels whole, so a value of a newer build is carried and read as the value it
is. The words are the format's own — `none`, `next_up`, `user` — the same
spellings the JSON payload uses, so the two encodings of one archive say the
same thing.

There are therefore no enum numbers to reserve: the schema has no enum, and
the numbers it does have belong to fields. `BackupProtoSchemaGuardTest` reads
the schema and holds the three rules it makes: a number belongs to one field,
a reserved number is not used, and every singular field has presence.

## Unknown fields are kept, and unknown rows are refused

A field this build does not know is a field of a newer payload, and it is
skipped rather than refused — that is what the wire format's unknown fields
are for, and it is why a payload of a version this build does not read is
refused on its version rather than on its content.

A **row** this build does not know — a removal of a kind nobody knows, a row
without its identity — is refused. Half a row is not a row, and the archive is
refused before a single row of it is written.

## The rollout happened: the JSON writer is gone, the JSON reader stays

A new export is written in **Protobuf**. The JSON writer is deleted: there is
no switch, no `DEFAULT` encoding and no way to ask for a JSON export — the
manifest of a new archive says `"protobuf"`, and the bytes are the mirror of
the rows in `backup.proto`.

The JSON **reader** stays, and it is not behind a switch either: every build
reads both encodings, and the archives that are already on people's devices —
every archive written before this change — are JSON. Issue #3768 asks for
exactly that: "Keep legacy readers and route restore by explicit
format/version metadata" and "No legacy reader removal".

### The deprecation policy of the legacy reader

The legacy JSON reader is removed only when the format says so, and the format
says so through its own version: the reader of a payload is chosen by the
number that belongs to the format it reads, and the reader of a JSON payload
is chosen by the manifest's `schemaVersion`. The JSON reader lives as long as
a JSON payload is a supported archive — that is, as long as
`BackupFormat.MIN_SUPPORTED_SCHEMA_VERSION` (1) is below the current
`json_schema_version` (9). Raising that floor above the oldest archive a person
may still hold is the decision that removes the reader; until then it stays,
and the schema version it serves is the one that moves.

The consequence is written down here rather than discovered later: **an
archive written by this build is not readable by a build that only knows
JSON.** The old build reads the manifest, does not know the field
`payloadEncoding`, ignores it, and tries to read the payload as JSON — and
fails, loudly, rather than restoring something wrong. This is the price of
the rollout, and it is why the rollout was a decision and not a side effect of
the implementation.

## The container's safeguards stay where they are

The export still writes to a temporary artifact and publishes it only when it
is whole; the import still validates the whole artifact before the first row
is written, and the restore is still one transaction. The switch of the
encoding changes what the bytes are and nothing else about how they are
written, checked or restored.

# Consequences

- The manifest of every archive written from now on carries two more fields,
  and says `"payloadEncoding": "protobuf"`. A build that knows the field
  routes by it; a build that does not know it ignores it and reads the
  payload as JSON — and fails on bytes that are not JSON, rather than
  restoring an archive that means something else.
- The JSON writer is deleted, so `ExportOptions.payloadEncoding` and
  `BackupPayloadEncoding.PROTOBUF_ROLLOUT_ENABLED` are gone with it: there is
  no way to write a JSON export any more, and the question "which format does
  a new backup have" has one answer in one place — Protobuf.
- `BackupDomain.buildManifest` takes the encoding as an argument and has no
  default: the manifest is a fact about the bytes and not a preference, so
  the caller says what it wrote. The legacy fixtures say `JSON` because they
  are legacy fixtures.
- A Protobuf payload is written by `BackupPayloadProtobuf`, in `commonMain`:
  Android and JVM write the same bytes for the same rows, because the encoder
  is not platform code.
- The deltas of a chain (`.delta`) stay JSON. The switch moves the base
  payload of an archive; the chain behind it is a different format with its
  own reader.
- The Protobuf schema is a new thing to keep: a field added to a row type is
  added to `backup.proto` as well, and the round-trip test over every field
  of every row is what notices when somebody forgets.

# Links

- Issues #3766 (audit), #3767 (design), #3768 (implementation).
- `docs/architecture/backup-protobuf-audit.md` — the audit the design came
  out of.
- `docs/architecture/backup.md` — where the parts of the archive live.
- `docs/decisions/2026-09-18-backup-format.md` — the container: the ZIP
  layout, the manifest and the checksum, all of which this decision leaves
  where they are.
