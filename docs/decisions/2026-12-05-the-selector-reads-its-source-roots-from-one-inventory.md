---
title: The selector reads its source roots from one inventory, and a build file is a build file at any depth
status: accepted
date: 2026-12-05
tags: [tooling, testing, ci, gates]
---

# The selector reads its source roots from one inventory

## Context

Issue #3371 owned the deletions that
`docs/decisions/2026-12-04-affected-test-selection-stays-custom.md` named, and
the fix for the false empty that same record measured: a change to
`shared/build.gradle.kts` selected **zero** test classes, while the
module-level plan selected **11 tasks** for the same path.

The script carried the production roots twice — `TREE_PATHS` and
`PRODUCTION_SOURCE_DIRS` — and neither list held `:core-base`, which the
canonical inventory of #3285 was supposed to own.

## Idea

Read the roots from one inventory, match the build files by the NAME of the
file rather than by a path, and let a test say when the inventory and the build
disagree.

## Decision

- **`config/source-roots.properties` is the inventory.** One module per line,
  `<module> = <production root>`. The selector reads it; it keeps no list of
  its own.
- **A build file is a build file at any depth.** `build.gradle.kts` and
  `settings.gradle.kts` are matched by name wherever they sit, and the build
  areas (`gradle/`, `build-logic/`, `gradle.properties`, `gradlew`) are the
  build-file tree as well.
- **The two marker tables stay two tables.** `TREE_WIDE_MARKERS` says a gate
  reads EVERY tree; `ROOT_MARKERS` says WHICH tree it names. The four markers
  that appear in both are not a duplication — merging them into one table
  needs a third column and encodes the same facts in more code, and dropping
  either half narrows the selection.
- **The selection does not change.** The modules whose production code the
  selector does not map yet (`desktopApp`, `adr-cli`, `import-cli`,
  `detekt-rules`, `tools/unwritten-properties`, `pro`) stay out of the
  inventory: adding a root changes WHICH tests a change selects, and that
  decision belongs to #3285.

## Rationale

- **A false empty is the worst answer the map can give.** A change to a module's
  build file selects nothing — the same answer the map gives for a change that
  breaks nothing. The gap was where the two strategies disagreed, and the
  disagreement was in the direction that hides work.
- **The name of the file is the rule that survives.** A module's build script is
  at `shared/build.gradle.kts` and the root script at `build.gradle.kts`; a
  list of paths has to be extended for every module the build declares, and the
  list is what was wrong.
- **One inventory, and a test that says when it is stale.** A module that is
  missing from the inventory is a module the map does not know, and a change in
  it selects nothing — so a test asserts that every KMP module of the build is
  in it, that every root exists, and that every module named is a module of
  `settings.gradle.kts`.
- **The contract is the thing to protect.** The selection for the representative
  changes of the earlier record is identical before and after, except for the
  build file that used to select nothing.

## Consequences

- `READ_TREES` (a constant nothing read) and `_reads_changed_tree()` (a
  function with no caller) are gone, and the deliberate omission of
  `core-database/schemas/` is a comment on the table that decides it.
- A change to a build file — the root's, a module's, the version catalogue's —
  selects the build-file tree instead of nothing.
- #3285 owns the canonical inventory. It extends this file (or replaces it with
  the Gradle project model) and decides which of the unmapped modules join.
- The map stays narrow where it can be and wide where it must be: the modules
  it does not map select nothing for a change in their production code, and
  that is a known gap, not an accident.

## Links

- Issue #3371 — this work
- Issue #3285 — the canonical source-root inventory
- Issue #3286 — the decision to keep the custom selector
- `docs/decisions/2026-12-04-affected-test-selection-stays-custom.md`
- `scripts/test-impact-map.py` — the selector
- `config/source-roots.properties` — the inventory
- `scripts/tests/test_test_impact_map.py` — the tests
