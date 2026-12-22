## Decision

See `docs/decisions/2026-12-21-one-protobuf-workspace-for-two-contracts.md`.

The snapshot manifest declares the wire version for itself and its chain. The
version 2 payload carries its kind explicitly; a delta carries its own cursor,
whole-row upserts and removal keys. Before applying a chain, validate each
entry against the base's version. Existing chains remain homogeneous by
starting a fresh chain at the first export across a schema boundary.

The common workspace uses separate package paths and existing Gradle Wire
consumers. A Git-based support floor identifies the releases checked by Buf.
