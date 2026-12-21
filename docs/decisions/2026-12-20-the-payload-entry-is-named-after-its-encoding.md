---
title: "The payload entry is named after its encoding, and the container is version 2"
date: 2026-12-20
status: accepted
supersedes: [2026-09-18-backup-format]
tags: [backup, format, container, versioning]
issue: 3779
---

# Context

The container of a backup is a ZIP with a manifest, a payload and the files of
the attachments. The layout of that ZIP has a version — `BackupFormat.FORMAT_VERSION`
— and the version has been `1` since the container was written.

The payload used to be JSON, and the entry it lived in was named `payload.json`.
The Protobuf rollout changed the bytes in that entry and left the name alone:
the ADR of 2026-12-18 said that the container is untouched and that "the payload
still lives in the entry named `payload.json`". The manifest says which
encoding the bytes are in, so the name was never needed to read the archive —
but the name was also never true of a new archive, and the version that says
"the layout of the container" was never asked to mean anything.

Two things are true at once now:

- the name of an entry is part of the layout of the container, and the layout
  has a version — so a renamed entry is a new version of the layout, not a
  detail;
- the archives of the rollout are already in the wild: they carry a Protobuf
  payload in an entry called `payload.json`. They cannot be made unreadable,
  and they cannot be told apart from the JSON archives by the name of their
  entry.

# Decision

## The container is version 2, and the payload entry is named after its encoding

`BackupFormat.FORMAT_VERSION` is `2`, and `BackupFormat.LEGACY_FORMAT_VERSION`
is `1` — the layout every archive had until the payload got an entry of its
own.

The names of the entries are:

| Constant | Value | What is in it |
|---|---|---|
| `ENTRY_MANIFEST` | `manifest.json` | the manifest — JSON, and always will be |
| `ENTRY_JSON_PAYLOAD` | `payload.json` | the JSON payload of an archive of v1 |
| `ENTRY_PROTOBUF_PAYLOAD` | `payload.pb` | the Protobuf payload of an archive of v2 |

`payload.pb` is the binary of a Protobuf; `payload.proto` is the file that
describes the schema, and a name that meant the second thing would have
misled everybody who opened the archive.

## The manifest says where the payload is, and the reader believes it

The encoding is still said by the manifest (`payloadEncoding`), and the
version still says which entry carries it. Together they are the routing, and
the routing is one table:

| container version | `payloadEncoding` | the entry the payload is in |
|---|---|---|
| 1 | absent or `json` | `payload.json` |
| 1 | `protobuf` | `payload.json` — the archives of the rollout |
| 2 | `protobuf` | `payload.pb` |
| 2 | `json` | refused — the layout of v2 has no JSON payload |

The bytes are never sniffed and the entry is never guessed:

- an archive that does not carry the entry its manifest promises is refused
  (`MissingPayloadEntry`);
- an archive that carries the payload under both names is refused as the
  ambiguous thing it is (`AmbiguousPayloadEntries`) — picking one of the two
  would be a decision about the contents of the archive that nobody made;
- a container version outside the versions this build reads is refused
  (`UnsupportedFormatVersion`) before its entries are looked at;
- a container of v2 with a JSON payload is refused (`UnsupportedContainerEncoding`).

The routing lives in one place — `BackupPayloadLocator`, in the backup layer —
and the codec is not part of it: the codec is told the name of the entry to
write, and it hands back every payload entry it found. The reader of the
payload (`BackupPayloadReader`) still chooses the decoder by the manifest and
by nothing else.

## What does not move

- `BackupFormat.protobuf_schema_version` stays `1`: the wire format of the
  payload did not change, only the name of the entry it travels in.
- `BackupFormat.json_schema_version` stays `9`, and
  `BackupFormat.MIN_SUPPORTED_SCHEMA_VERSION` stays `1`.
- The checksum is still SHA-256 over the payload bytes — the bytes of the entry
  the payload is in.
- The JSON reader stays. The archives of v1 are read: the JSON ones as JSON,
  and the Protobuf ones as Protobuf, because their manifest says so.
- The safeguards of the container stay where they are: the export writes to a
  temporary artifact and publishes it only when it is whole, the import
  validates the whole artifact before the first row is written, and the restore
  is one transaction.

# Consequences

- A new archive says `"formatVersion":2` and carries `payload.pb`. A build
  that only knows the layout of v1 refuses it — by the version, before it
  looks at the entries — so it fails loudly instead of restoring something it
  cannot describe.
- The archives of the rollout — Protobuf in `payload.json`, container of v1 —
  are still read. The name of the entry does not decide anything; the manifest
  does.
- The name of the payload entry is now true of a new archive, which is what a
  person opening the archive with a ZIP tool sees.
- The codec port carries the name of the payload entry (`BackupCodec.export`)
  and hands back the entries it found (`CodecReadResult.payloadEntries`)
  instead of one payload it chose. The choice is the manifest's, and it is made
  in the backup layer.
- The dataset directory of the generator keeps its own form (`manifest.json` and
  `payload.json` side by side): it is not an archive, and the directory form is
  its own thing.

# Links

- PR #3779 — the Protobuf payload the rollout wrote.
- `docs/decisions/2026-12-18-protobuf-backup-payload.md` — the rollout; the
  sentence about the container being untouched is what this decision replaces.
- `docs/decisions/2026-09-18-backup-format.md` — the container this decision
  supersedes.
- `docs/architecture/backup.md` — where the parts of the archive live.
- `docs/architecture/backup-protobuf-audit.md` — the audit of the format.
