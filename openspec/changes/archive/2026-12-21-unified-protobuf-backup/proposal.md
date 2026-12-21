# Unified Protobuf backup payloads

## Why

New full snapshots use Protobuf while incremental backup changes use JSON.
The two contracts duplicate encoding concerns, cross-platform byte determinism
needs direct coverage, and unsupported archives need actionable restore feedback.

## What Changes

- Encode full and delta backups with one typed Protobuf envelope.
- Retain explicit legacy JSON and Protobuf v1 restore routes.
- Display localized update guidance for unsupported payload formats or versions.
- Validate both schema contracts with the shared Buf workspace and release window.

## Impact

Backup export, local chain bookkeeping, encrypted cloud restore, and format
error notifications. Sync retains its own wire model and schema versions.
