---
title: "The backup versions are named for the format they belong to"
date: 2026-12-18
status: accepted
tags: [backup, protobuf, format, versioning]
---

# Context

`BackupFormat` holds the numbers of the backup format:

- the version of the ZIP container (`FORMAT_VERSION`);
- the version of the **row shape** — what a task, a note or a tag looks like
  (`SCHEMA_VERSION`, 9);
- the version of the **Protobuf wire format** — the shape of `backup.proto`
  (`PAYLOAD_SCHEMA_VERSION`, 1);
- the floor under which an archive is refused (`MIN_SUPPORTED_SCHEMA_VERSION`).

Two of those numbers are called after *what they are not*: `SCHEMA_VERSION`
says nothing about the format it belongs to, and `PAYLOAD_SCHEMA_VERSION`
says "payload", a word this codebase uses for several things at once — the
body of the archive, the DTO that holds it, the file it is written to. The
file that holds the numbers is the one place where the difference has to be
obvious, and it was the one place where it was not: a reader of
`BackupFormat.kt` saw two numbers and had to know already which is which.

The change to Protobuf made the confusion real rather than cosmetic. Before
it there was one payload format and one row shape, and one number; now there
are two formats and two row shapes, and the names have to say which belongs
to which.

# Decision

**The two schema versions are named for the format they belong to.**

| Was | Is | What it says |
|---|---|---|
| `BackupFormat.SCHEMA_VERSION` | `BackupFormat.json_schema_version` | the shape of a row as **JSON** carries it — the number the JSON reader is routed by and the number the row migrations move |
| `BackupFormat.PAYLOAD_SCHEMA_VERSION` | `BackupFormat.protobuf_schema_version` | the shape of the **Protobuf** wire format — the number the Protobuf reader is routed by |

The other two numbers keep their names: `FORMAT_VERSION` is the container's
own, and `MIN_SUPPORTED_SCHEMA_VERSION` is the floor of the row shape — the
JSON one — which is what the row migrations and the legacy reader move
against.

**The names in `backup.proto` do not move.** The schema file has its own
fields, `schema_version` and `payload_schema_version`, and they stay: they are
the wire contract of that file, and renaming them would be a change of the
schema — a change that, by the rule written at the top of the file, raises
`protobuf_schema_version` on its own. A rename of a constant is not a change
of the format; a rename of a field of the format is.

## The questions this change answers

The audit and the specification left a list of questions open. They are closed
here in one place, and each answer names the record that carries it:

| Question | Answer | Where it is recorded |
|---|---|---|
| Unknown Protobuf fields | The archive is refused **by the version of the schema** — before a byte of it is read | `2026-12-18-protobuf-backup-unknown-fields` |
| Keeping unknown fields | Not implemented | `2026-12-18-protobuf-backup-unknown-fields` |
| Upgrading Square Wire for unknown fields | Not needed: Wire 7.2.2 has no API for them, and the refusal by version removes the need | `2026-12-18-protobuf-backup-unknown-fields` |
| Any change to `backup.proto` | Raises `protobuf_schema_version` — always, including a field that is only added | `2026-12-18-protobuf-backup-unknown-fields`, and the rule at the top of `backup.proto` itself |
| JSON export | Removed: a new archive is written in Protobuf, and there is no way to ask for a JSON one | `2026-12-18-protobuf-backup-payload` |
| JSON import | Kept: every archive written before this change is JSON, and it is still readable | `2026-12-18-protobuf-backup-payload` |
| Removing the JSON reader | Only by a separate architectural decision | `2026-12-18-the-json-reader-goes-with-the-floor` |
| Raising `MIN_SUPPORTED_SCHEMA_VERSION` | Only on a deliberate decision to stop supporting the archives below it — never to tidy the code away | `2026-12-18-the-json-reader-goes-with-the-floor` |

# Rationale

- **The name is the cheapest place to say which format it is.** A version
  number that does not say what it versions has to be decoded by whoever
  reads it next, and the decoding is where the mistakes happen: a reader
  routed by the wrong number reads an archive as if it were the current one.
- **The names follow the format, not the other way round.** The rows and the
  wire are two different contracts, and the two numbers say so: one is
  `json_`, the other is `protobuf_`. Nothing in the codebase has to know
  which one is "the" version.
- **The constant names and the schema names are different things.** A constant
  is this repository's own vocabulary; a field of `backup.proto` is the
  format's vocabulary, and the format does not rename itself because a
  constant was renamed.

# Consequences

- Every reference to the two constants is renamed — in the code, in the tests,
  in the specification and in the documentation. There is no alias and no
  deprecation: the names never shipped in a release, so nothing outside this
  change depends on them.
- The naming test in `BackupEncodingBoundaryTest` follows the rename: the
  version of the payload schema still does not leak out of the format layer.
- The rule of the schema file — *any change to `backup.proto` raises the
  version* — now names the constant it raises
  (`BackupFormat.protobuf_schema_version`), and is true of the file as it
  stands.
- The names say which format they belong to; the two versions still move for
  their own reasons, and neither of them is the version of the application.

# Links

- `docs/decisions/2026-12-18-protobuf-backup-unknown-fields.md` — the refusal
  by version, and why unknown fields are not carried.
- `docs/decisions/2026-12-18-protobuf-backup-payload.md` — the JSON writer
  being gone and the JSON reader staying.
- `docs/decisions/2026-12-18-the-json-reader-goes-with-the-floor.md` — the
  lifetime of the legacy reader and the floor under it.
- `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupFormat.kt` —
  the constants themselves.
- `shared/src/commonMain/proto/backup.proto` — the schema, and the rule about
  its version at the top.
- `docs/architecture/backup.md` — the four versions of the backup format.
- `specs/017-protobuf-backup/` — the specification and the plan of this change.
