# Backup format audit (issues #3766-#3768)

## Container

- ZIP archive (container format version 2), `BackupFormat.FORMAT_VERSION`; version 1 is read, not
  written.
- Entries: `manifest.json`, `payload.pb`, `attachments/` — in version 1 the payload entry was
  `payload.json` and held either JSON or Protobuf.
- Encryption/signing: encrypted archive (`EncryptedArchive`), password or device key (`ArchiveSealer`), chain of frames (`ArchiveChain*`).
- Compression/checksum: SHA-256 per manifest; the payload is JSON or Protobuf, and the container does not know which.

## Payload schema

- `BackupFormat.json_schema_version = 9`, `MIN_SUPPORTED_SCHEMA_VERSION = 1`.
- `BackupPayload` kotlinx-serializable data class with all entity DTO lists + removals map.
- Entry names: `BackupFormat.ENTRY_JSON_PAYLOAD` (`payload.json`) and
  `BackupFormat.ENTRY_PROTOBUF_PAYLOAD` (`payload.pb`).

## Versions

- 9 schema versions, migrations in `BackupMigrations.kt`.
- Legacy readers retained; version routing by `schemaVersion` field in payload.
- The payload format has a version of its own: `BackupFormat.protobuf_schema_version = 2`
  is the version of the Protobuf wire format, and it moves for reasons of its own.
- Four versions are independent of each other, and none of them is the version of the app:
  the container version (`BackupFormat.FORMAT_VERSION`), the row schema
  (`BackupFormat.json_schema_version`), the payload wire schema
  (`BackupFormat.protobuf_schema_version`) and the app version (`appVersion` in the manifest,
  which never takes part in reading). Any change to `proto/backup/v1/backup.proto`
  raises `protobuf_schema_version` — the rule is written in the schema file itself.

## Unknown fields

**The target strategy: refuse a payload that carries a field this build cannot read, and
keep DTO and schema in mechanical parity. Carrying unknown fields through the whole path is
not a goal.**

Why the strategy is what it is, and what was checked before it was chosen:

- **Wire 7.2.2 has the hook, but no way to carry the fields out.**
  `ProtoReader.readUnknownField(tag)` is public and `open`, and the generated code calls it for
  every field it does not know — so a reader can refuse there. What the library does not offer
  is a cheap path that carries such a field through a DTO and back out; there is nothing to
  build the "keep the unknown" path on, and nothing is built "just in case".
- **Default Wire decoding drops an unknown field silently.** The strict production reader
  refuses such a field; `BackupPayloadProtobufTest` checks the refusal. A silent loss is
  exactly what the refusal prevents.
- **The version is not a promise about the bytes.** A payload that says the current
  `payload_schema_version` and carries a field that is not in the current schema passes a
  version check: the version is a number inside the bytes, and the bytes may say anything. So
  the payload is checked by its content as well — the reader refuses a field it cannot read
  while the bytes are read (`BackupProtobufStrictReader`).
- **A DTO that carried the unknown data would break the model.** The rows are converted to DTOs
  and back; a DTO that also carried opaque wire data would no longer be "the row of the
  account", and the room schema would have to know about the wire format.
- **A payload of a version this build does not read is refused whole.** Unknown fields only
  exist in a payload of another version, and that payload is refused before a byte of it is
  read (`BackupPayloadReader.decodeProtobufPayload`); a payload that carries an unknown field
  inside the current version is refused by the same reader, before the rows are migrated and
  before a row is written.

What keeps the strategy honest is mechanical, not deliberate: `BackupProtoDtoParityTest`
compares the fields of every DTO with the fields of `backup.proto` in both directions, so a
field added to one side and forgotten on the other fails the build rather than failing a
person's restore.

The strategy is worth revisiting only if Wire gains a cheap and reliable way to carry
unknown fields **and** importing a newer archive into an older build becomes a real
requirement. That would be a separate decision with an ADR, not a quiet extension of the DTOs.

## Payload encoding

- Two encodings: `BackupPayloadEncoding.JSON` and `BackupPayloadEncoding.PROTOBUF`.
- The manifest says which one the payload is in (`payloadEncoding`, `payloadSchemaVersion`);
  the reader is routed by that name and never by what the bytes look like.
- A manifest that names no encoding is a legacy manifest, and a legacy payload is JSON.
- The Protobuf schema is `proto/backup/v1/backup.proto`, generated with Wire;
  the mirror of `BackupPayload` is `BackupPayloadProtobuf.kt` (`commonMain`, so Android and
  JVM write the same bytes).
- The rollout has happened: a new export is written in Protobuf, and the JSON writer is
  deleted — there is no switch and no `DEFAULT` encoding any more. The JSON reader stays,
  because every archive written before the rollout is JSON and #3768 asks that the legacy
  readers remain; it is removed only when the format's own floor
  (`BackupFormat.MIN_SUPPORTED_SCHEMA_VERSION`) moves above the oldest archive in the wild.
- The container's layout has moved, and the layout has its own version: the payload of a new
  archive is in `payload.pb`, and the container version is 2. The archives of version 1 — JSON,
  and the Protobuf ones the rollout wrote under the name `payload.json` — are still read: the
  reader routes by the manifest's container version and encoding, never by the bytes. The
  checksum is still SHA-256 over the payload bytes, and the export and the import keep their
  atomicity (ADR `2026-12-20-the-payload-entry-is-named-after-its-encoding`).

## The layout of the container

| `formatVersion` | `payloadEncoding` | The entry the payload is in |
|---|---|---|
| 1 | absent or `json` | `payload.json` |
| 1 | `protobuf` | `payload.json` — the archives of the rollout |
| 2 | `protobuf` | `payload.pb` |
| 2 | `json` | refused: the layout of v2 has no JSON payload |

The routing lives in one place (`BackupPayloadLocator`), the codec hands back every payload entry
it found, and there is no fallback: an archive without the entry its layout names is refused, and
an archive with the payload under both names is refused as ambiguous.

## Data categories

See docs/architecture/backup.md inventory (backed-up/excluded/reconstructible).

## Atomicity

- Export stages to temp, validates, publishes to document only after complete serialization/flush (`BackupExportAtomicityTest`).
- Import validates complete artifact before committing; transaction boundary.
- The encoding of the payload changes neither: a refused payload is refused before the first
  row is written, and a failed export leaves the previous archive where it was.

## Import: the order of the checks

Every check that can say "this archive is not ours" runs **before the first write**:

| Step | Checked | Refused as |
|---|---|---|
| 1 | container: structure, encryption, chain limits | `ArchiveEnvelopeError` |
| 2 | manifest: container version, row schema version (and too old), app name | `UnsupportedFormatVersion`, `UnsupportedSchemaVersion`, `SchemaTooOld`, `ForeignArchive` |
| 3 | the layout: the entry the container version and the encoding name, and that it is the only one | `MissingPayloadEntry`, `AmbiguousPayloadEntries`, `UnsupportedContainerEncoding` |
| 4 | checksum of the payload, and encoding with payload schema version — **by the manifest, never by the bytes** | `ChecksumMismatch`, `UnknownPayloadEncoding`, `UnsupportedPayloadSchemaVersion` |
| 5 | decoding: the row shape the body declares against the one the manifest declares, then the migration of the rows | `MalformedPayload`, `SchemaVersionMismatch` |
| 6 | the manifest's counts against the rows the payload actually holds | `ManifestCountsMismatch` |
| 7 | the transaction: rows, links, removals, attachments | rollback, nothing changed |

Step 4 refuses an archive whose manifest and whose payload do not agree about the shape of the rows: the manifest schemaVersion and the body schema_version (Protobuf) or schemaVersion (JSON) are the same number in the same numbering system, and an archive whose two numbers differ does not hold together (`BackupPayloadError.SchemaVersionMismatch`, ADR `2026-12-19-the-manifest-and-the-payload-must-agree-on-the-shape`). The refusal comes before the migration and before the first write, and it names both numbers.

Step 6 was a gap in the implementation and is now closed: `BackupDomain.validateCounts`
compares every kind of `EntityCounts` with the payload's own rows and refuses the archive
before anything is written, naming the kinds that disagree ("tasks: the manifest says 7, the
payload holds 1").

A link that names a row the archive does not carry is **resolved**, not refused: the export
refuses an archive whose link has no owner (`BackupPayloadConsistency`, a torn read), and the
import resolves the far end of a link against the rows the restore will write
(`BackupReferences.kt`): an own pointer is cleared, a join row is not written. The row it
belongs to is still restored — on its own.

## Tests

- `BackupRoundTripTest`, `BackupChainTest`, `BackupExportAtomicityTest`, `BackupInventoryTest`, migration tests.
- `BackupPayloadProtobufTest` — every field of every row comes back; a payload of a version
  this build does not read, a row without its identity and a removal of an unknown kind are
  refused.
- `BackupProtobufArchiveTest` — the manifest says which encoding the archive carries, a
  Protobuf archive is restored, a legacy archive is restored, and an archive that says one
  thing and carries another, an unknown encoding and a version from the future are refused
  without touching the account.
- `BackupProtoDtoParityTest` — every field of every DTO has a place in `backup.proto` and
  every field of the schema has a place in the DTOs, in both directions.
- `BackupEncodingBoundaryTest` — outside `core/backup/` there is no mention of Wire, of the
  generated `*Proto` types and of `BackupFormat.protobuf_schema_version`.
- `BackupEveryKindRestoreTest` — a hand-written Protobuf archive restores a row of every
  kind, keeps the removed rows out and writes the attachment bytes as they were.

## Follow-up

Since schema v2, new full snapshots and deltas share the typed Protobuf contract;
legacy chains are still readable. The network protocol remains independent of
backup payloads. See [backup.md](backup.md) and [protobuf-contract-gate.md](protobuf-contract-gate.md).
