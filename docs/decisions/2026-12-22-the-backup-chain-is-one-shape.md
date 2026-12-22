---
title: "A backup chain is one shape: every frame carries the version the manifest names"
date: 2026-12-22
status: accepted
tags: [backup, protobuf, format, restore, migrations]
---

# Context

An archive is not always one file. It can be a **chain**: a base snapshot and
the changes that follow it, each change holding the rows that differ from
what came before. The base carries a manifest, and the manifest names the
shape of the rows (`schemaVersion`) and the encoding of the payload
(`payloadEncoding`, `payloadSchemaVersion`).

The reader read the base against the manifest and read every change against
the change itself: the JSON branch compared the change's own version with the
version of the rows it carried, and the Protobuf branch compared the wire
version with the manifest's. Nothing compared the version a change declares
with the version the base's manifest names.

So a chain could hold frames of two shapes: a base of shape 9 and a change of
shape 8, each of them readable on its own. The change was then migrated on its
own, and the account came back with the rows of the base and the rows of the
change in it — rows of two shapes, merged into one account, by a restore that
reported success.

The manifest is the one thing that says what the chain is: it is the frame
that is authenticated, and the wire version of every other frame is already
taken from it. The row shape was the one thing about the chain that was taken
from the frames themselves.

# Idea

A chain is one archive, and an archive is one shape. The manifest says which,
and every frame of the chain says the same — so the reader compares, and
refuses the chain that disagrees.

The refusal has to come before anything is written, and it has to name the two
numbers that disagree: a person whose backup does not restore is told what
the archive says and what the change says.

# Decision

**Every frame of a chain carries the row schema version the base's manifest names, and a frame that disagrees is refused.**

- `BackupPayloadReader.decodeDelta()` decodes the change in both branches —
  JSON and Protobuf — and then checks the chain's contract in one place,
  before the migration and before any row is written:
  - the change's `schemaVersion` is the manifest's `schemaVersion`;
  - the change's `schemaVersion` is the version of the rows the change carries.
- A disagreement is `BackupPayloadError.SchemaVersionMismatch`, the error the
  reader already uses for a manifest and a payload that name different shapes.
- The version is never guessed and never fixed up. The reader cannot know
  which of the two numbers is the right one, and a reader that picked one
  would restore the rows of an archive it cannot describe.
- The wire version of a frame is still taken from the manifest, and not from
  the bytes of the frame — that is unchanged.
- A chain of one shape is still migrated as a whole: a chain written by an
  older build is a chain of that older shape, and it is walked up to this
  build's shape by the same chain of migrations (ADR
  `2026-12-22-the-reader-migrates-every-payload`).

# Rationale

- One place decides the contract of the chain. The two branches of the reader
  decode differently — that is what an encoding is — and they agree on
  everything else.
- The check is on the boundary of the decoding, so a chain that does not hold
  together is refused before the first row of it is written: the account is
  left exactly as it was found.
- The error that says so is the error the reader already has for a manifest
  and a payload that disagree about the shape of the rows — no new error and
  no new vocabulary for a failure that already had a name.

# Consequences

- A chain whose change declares another shape does not restore, and the rows
  of the account it was restored into are untouched.
- A chain written by an older build still restores: the manifest of that chain
  names the older shape, and every frame of it carries that shape.
- The legacy paths are untouched: a JSON base takes JSON changes, a Protobuf
  v1 base takes JSON changes, and a Protobuf v2 base takes Protobuf changes —
  and each of them still takes only the changes of the shape its manifest
  names.

# Links

- `docs/decisions/2026-12-22-the-reader-migrates-every-payload.md` — who
  migrates the payload, and what the migration walks.
- `docs/decisions/2026-12-19-the-manifest-and-the-payload-must-agree-on-the-shape.md`
  — the same contract for the base and its manifest.
- `docs/decisions/2026-10-26-incremental-backups-are-a-chain-of-deltas.md` —
  what a chain is.
- `docs/architecture/backup.md` — where the parts of the archive live.
