---
title: "The reader migrates every payload, whatever its encoding"
date: 2026-12-22
status: accepted
tags: [backup, protobuf, format, restore, migrations]
---

# Context

The rollout of the Protobuf payload (#3766, #3767, #3768) made the manifest
say how a payload is written, and the reader read the payload by that word.
The reader grew two branches, and they did not say the same thing:

- the JSON branch decoded the payload and walked it up to this build's shape
  with the migration chain;
- the Protobuf branch decoded the payload and returned it as it was.

Two consequences followed, and both of them are the same defect seen twice.
The first is the branch itself: a Protobuf **delta** of an older shape was
applied to a migrated base, so the account came back with rows of two shapes
in it — the fields the old build did not have came back as the defaults of
the DTOs, not as the values the migration says they hold. The second is the
decoder under it: `BackupPayloadProtobuf.checkRowShape` refused every row
shape that was not the shape of this build, so the archive was not migrated
wrong — it was refused, with a `MalformedPayload` that says the archive does
not hold together, when it did.

The reason the branch could differ is worth writing down: the migration chain
is a chain of changes to a **JSON document** (`BackupMigrations` steps take a
`JsonObject` and give a `JsonObject`), and the Protobuf payload is not a JSON
document — it is bytes. Passing those bytes to the chain was not an option,
and the branch was left without a way in.

# Idea

The chain does not care how the rows were written. It cares what they say.
Two archives that hold the same rows are the same payload, and a migration
that depends on the encoding says one thing about a JSON payload and another
thing about a Protobuf payload — which is the defect, restated as a rule.

So the content the chain walks is the content of the payload: the decoded
rows, written as JSON by the same `StableJson` and the same
`BackupPayload.serializer()` that the JSON archive is written with. That
document is the same document the JSON archive is, and the same chain walks
it.

# Decision

**The reader migrates every payload, and the migration walks the content of the payload, not the bytes it arrived in.**

- `BackupPayloadReader` migrates the base and the delta, of every encoding.
  The importer receives a payload that is already this build's shape, and it
  no longer migrates anything: it applies rows, and the shape of the rows is
  not its question.
- A JSON payload is migrated from the bytes it arrived in — those bytes are
  already the document the chain walks. A Protobuf payload is migrated from
  the canonical JSON of the decoded payload.
- `BackupPayloadProtobuf` accepts a row shape from
  `BackupFormat.MIN_SUPPORTED_SCHEMA_VERSION` up to
  `BackupFormat.json_schema_version`: an older shape is an older build's
  payload, and the reader walks it up. A shape from the future is refused by
  `BackupPayloadError.UnsupportedSchemaVersion`, and a shape below the floor
  by `BackupPayloadError.SchemaTooOld`.
- The wire format, the field numbers and `BackupFormat.protobuf_schema_version`
  do not move: none of this says anything about how the rows are written.

# Rationale

- One place decides the shape of the rows. The importer used to migrate the
  base and the reader used to migrate the delta, and the two answers to
  "what shape are these rows in" could differ. The reader knows the encoding
  and the manifest; the importer knows neither.
- The chain stays the one chain. `BackupMigrations` is unchanged, and the
  steps are the same steps in the same order for every encoding — a JSON
  payload of shape 8 and a Protobuf payload of shape 8 that hold the same rows
  come out of the chain the same.
- The refusal stays where it belongs. A payload of a shape this build does not
  know is refused by the version it names, before any row of it is written,
  and the account is left exactly as it was found.

# Consequences

- A Protobuf chain written by an older build restores. Before this decision
  the base was refused outright and the delta was applied un-migrated.
- `BackupImporter.import` has one step fewer: the migration is not its step
  any more, and the payload it applies is already migrated.
- The Protobuf decoder no longer refuses an older row shape. That refusal was
  the second face of the same defect: it made the archive unreadable instead
  of reading it and walking it up.
- The migration of a Protobuf payload costs one serialization of the decoded
  rows, and it happens before the first row is written.

# Links

- Issue #3880, the pull request that unified the Protobuf backups and
  protected the released schemas.
- `docs/decisions/2026-12-18-protobuf-backup-payload.md` — the payload
  format and the rollout.
- `docs/decisions/2026-12-19-the-manifest-and-the-payload-must-agree-on-the-shape.md`
  — the row shape the manifest and the payload have to agree about.
- `docs/architecture/backup.md` — where the parts of the archive live.
