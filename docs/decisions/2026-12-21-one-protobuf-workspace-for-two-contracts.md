---
title: "One Protobuf workspace protects two independently versioned contracts"
date: 2026-12-21
status: accepted
tags: [protobuf, backup, sync, build, versioning]
---

## Context

Sync and Backup both generate Kotlin with Wire. Only the Sync schema lived in
the Buf workspace. Backup snapshots used Protobuf, while changes in an encrypted
backup chain used JSON. Checking only the latest Git schema leaves earlier
supported clients exposed to incompatibility.

## Idea

Use the workspace for both contracts and make a backup envelope distinguish a
snapshot from changes using the existing typed row messages. Compare schemas
against the supported release window as well as the comparison branch.

## Decision

Backup joins `proto/backup/v1` with the existing field numbers and generated
Kotlin package. Wire generation stays with each owning Gradle module. Backup
wire schema version 2 adds an explicit payload kind and a delta cursor. The
row lists represent upserts, with removal keys applied after them. The base
manifest's wire version determines which encoding each chain frame uses.
JSON and Protobuf v1 bases still route to legacy JSON changes. The first export
across the version boundary starts a fresh base; it can never mix encodings
within the new chain. No new encryption container format is necessary.

Removal kinds and keys have canonical order. Export sorts unordered database
rows by key, retaining explicit conversation ordering. The codec preserves
repeated row and ordered nested list order. Suppressed tag IDs are a set and
are sorted and deduplicated. Unsupported format/version errors keep their structured codes
and give localized update-and-retry guidance at the application notification.

The compatibility window starts at the Git commit integrating Sync v1 and
includes all descendant release tags. Moving the floor requires reviewed
support retirement. Buf compares distinct schema trees from the window using
immutable Git revisions, with the latest comparison first. The pre-workspace
Backup schema is also read from a fixed Git revision with only its package/path
normalized, preserving the v1 archive baseline independently of client retirement.
Backup's strict reader rejects unknown fields, so Buf also forbids deleting
existing Backup fields. Sync retains its existing field reservation policy.

## Rationale

The manifest is already authenticated as part of the sealed base and is the
source of encoding information. Keeping chains homogeneous avoids sniffing
frames, redundant metadata and new crypto framing. Restarting from the newly
exported full state retains the existing bounded-chain behavior. A shared
workspace keeps one structural gate without conflating dynamic Sync documents
and typed Backup rows.

## Consequences

Older builds refuse new schema-v2 snapshots. The readers for prior backups
remain available. Release client compatibility and backup archive lifetime are
independent. Both schema subtrees run through the workspace's Buf policies
and the pinned Wire generator.

## Links

- #3763, #3799, #3800, #3801, #3802
- `docs/architecture/backup.md`
- `docs/architecture/protobuf-contract-gate.md`
