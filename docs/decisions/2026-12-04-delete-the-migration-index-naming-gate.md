---
title: "Delete the migration index naming gate"
status: accepted
date: 2026-12-04
tags: ["ci", "gates", "database"]
issue: "#3366"
---

# Delete the migration index naming gate

## Context

The static lane ran `scripts/ci/check-migration-naming.py`. The script scans
Kotlin sources for `CREATE INDEX` and requires the index name to start with
`index_`. It does not verify the documented `index_<table>_<cols>` structure,
uniqueness, SQL validity or migration correctness — the prefix is the whole
of the rule.

The schema has other owners, and they are the ones that read the schema:
`scripts/check-room-schema-integrity.py` compares the entities with Room's
exported snapshots, and the migration round-trip tests write a migration and
read the result back. Neither reads an index *name* as a contract; Room does
not promise one. The gate therefore added a repository-wide Kotlin text scan
and a script plus a test to maintain, in exchange for a style.

Every index the tree has today already uses the prefix, so the gate has never
changed a migration — it only confirms a convention.

## Idea

A naming convention is not a data-integrity guarantee. The checks that own
the schema stay; the stylistic gate goes.

## Decision

- Delete `scripts/ci/check-migration-naming.py` and
  `scripts/tests/test_check_migration_naming.py`.
- Remove the `gate: migration index names follow convention` step from
  `hk.pkl` and the `migration index names follow convention` step from
  `.github/workflows/ci.yml`.
- Keep `scripts/check-room-schema-integrity.py`, the Room exported-schema
  validation and the migration round-trip tests exactly as they were.
- Change no index name, no migration SQL and no database schema.
- The inventory row for this gate (`docs/decisions/2026-12-03-the-static-gate-inventory-keeps-only-concrete-invariants.md`,
  #15) becomes **DELETE**, and the inventory's counts follow.

The one place that still names the prefix states a fact about Room: a
hand-written partial index has to be named the way Room names it, or Room's
schema diff flags the mismatch. That requirement is Room's, not the
repository's, and no gate here enforces the prefix.

## Rationale

- The failure the gate reports is a style that drifted. Nothing in the
  product, the data or the build depends on it, and the checks that would
  catch a broken schema do not read the name.
- A repository-wide Kotlin text scan is a cost every pull request that
  touches Kotlin pays, for an answer a reader gives by looking at the
  migration.
- Deleting the gate weakens nothing that was protecting the database: the
  schema owners are untouched, and the round-trip tests still write every
  migration and read the database back.

## Consequences

- One gate fewer in the static lane and in the local loop.
- The prefix is no longer enforced by anything. A new index may be named
  anything, as long as Room agrees with the exported schema.
- The inventory counts change: 51 KEEP, 10 MOVE, 27 DELETE, 1 REPLACE.

## Links

- Issue #3366 (parent #3354)
- `docs/decisions/2026-12-03-the-static-gate-inventory-keeps-only-concrete-invariants.md`
- `scripts/check-room-schema-integrity.py`
- `.agents/skills/singularity-todo-room-migration/SKILL.md`
