# core/backup-codec Specification

## Purpose

Preserve backup snapshots and changes across app versions and platforms, with
explicit payload metadata, deterministic binary encoding, and actionable restore
failures.

## Requirements

### Requirement: Typed backup payloads

New full snapshots and incremental changes SHALL use Protobuf with explicit
kind and schema version, shared typed rows, and delta removals. The encoding
and version SHALL be determined from the base manifest for a chain.

#### Scenario: Export and restore a chain

- **WHEN** a full snapshot is followed by edits and deletions
- **THEN** the snapshot and changes use the same Protobuf schema, and restoring
  the chain applies the changes in their original order, with removals last
  within each change

#### Scenario: Restore existing backups

- **WHEN** a legacy JSON base or Protobuf v1 base is restored with its JSON delta chain
- **THEN** the reader restores it through the declared legacy format

#### Scenario: Refuse inconsistent metadata

- **WHEN** the payload's declared kind or version disagrees with the expected kind or version
- **THEN** the restore is refused before any rows or attachment files are written

### Requirement: Deterministic bytes

The application SHALL preserve ordered repeated lists and canonically order
unordered database rows, removal kinds and keys, and suppressed tag IDs,
producing identical bytes for the same logical input on Android and JVM.

#### Scenario: Equivalent backup payloads

- **WHEN** both platforms encode equivalent rows and removal maps with different insertion order
- **THEN** their binary payloads match byte for byte, including explicit scalar presence

### Requirement: Unsupported backup notification

The application SHALL tell the user to update the app and retry when the backup
uses an unsupported payload encoding or schema version.

#### Scenario: Restore an unsupported backup

- **WHEN** a restore reports an unsupported format or schema
- **THEN** localized update-and-retry guidance is displayed and the precise failure code is preserved

#### Scenario: Restore with an unrelated failure

- **WHEN** a restore fails because of corruption, wrong password or checksum mismatch
- **THEN** the corresponding failure message is displayed
