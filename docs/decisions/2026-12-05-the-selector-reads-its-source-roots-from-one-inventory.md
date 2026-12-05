---
title: The selector reads its source roots from one inventory, and the build checks that inventory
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

The first version of the fix moved the roots into a file
(`config/source-roots.properties`) and left the rest to the reader: the file
was parsed leniently, the platform source sets were still covered by a RULE
("a source set whose name ends in `Main` is production"), and nothing compared
the file with the build. A malformed line was skipped, a duplicate overwrote
its predecessor, and a module the file did not name was a module the map did
not know — silently, because the failure mode of a stale inventory is a
**smaller** selection and not a red build.

The second version made the inventory a file that is CHECKED — a strict
loader for the facts the file carries, and a Gradle task for the facts only
the build knows. But the facts it compared were still CONVENTIONS, on both
sides:

* production-ness was a rule in Python: a source set whose name ends in
  `Main` holds production code. The rule covered the platforms of today and
  said nothing about a source set the build calls production under another
  name;
* the correspondence between a root and the directory of its source set was
  the naming convention `<module>/src/<source set>` — a root was the right
  one because it was spelled the way the convention spells it, not because
  the build compiled the code from there.

Both are silent. A convention cannot be checked against the build, and a
convention that holds for every root of today holds just as long as nobody
writes a root that breaks it.

## Idea

Make the inventory a file that is CHECKED, and make the check compare it with
what the BUILD says: the source sets of every module, the directories those
source sets are compiled from, and which of them hold production code.

## Decision

- **`config/source-roots.tsv` is the inventory.** One root per line, four
  tab-separated fields: the Gradle module, the source set, the root, and the
  trees of the selector the root belongs to (`-` for none). Every production
  source set of every covered module is there — `commonMain`, `androidMain`,
  `jvmMain`, `jvmAndroidMain` — so the platform roots are written down
  instead of covered by a rule.
- **`config/source-roots-excluded.tsv` is the other half.** The modules the
  selector deliberately does not map are named there, each with the reason.
  "Not covered" is a fact, and a module in neither file is a module the build
  has and the inventory does not know.
- **The loader is strict and fails loudly.** Both files are mandatory; every
  non-empty line has to match the format; the module and the root are
  mandatory; duplicates are refused; every root has to exist; a root has to
  belong to the module it names and to stay inside the repository (an
  absolute path or a `..` is an error); a source set that says it holds
  tests is refused; and every problem is reported at once. The selector
  refuses to answer over a broken inventory (exit code 2) — a broken input is
  not an empty answer.
- **The build reports what the build has.** The Gradle task
  `writeSourceRootsModel` writes one line per source set: the module, the
  directory of the module, the source set, whether it holds production code,
  and the directories the build compiles it from. A module with no source
  sets of its own is a line too — it is a module of the build, and the
  inventory has to say whether it maps it or excludes it.
- **Production-ness comes from the build.** A Kotlin source set holds
  production code when it belongs to the compilation the build calls
  `main` — for a multiplatform module that is the whole platform chain
  (`commonMain`, `androidMain`, `jvmMain`, `jvmAndroidMain`), for a JVM
  module the source set `main`. An Android module holds production code in
  the AGP base source set `main`. A source set with no directory holds no
  code and is not required in the inventory.
- **The correspondence is proved by the directories, not by the name.** The
  root of a source set has to HOLD every directory the build compiles that
  source set from, and must not hold the directory of another source set.
  The `<module>/src/<source set>` convention is not enforced anywhere: the
  build's directories are the fact, and the inventory says where they are.
- **`scripts/check-source-roots.py` JUDGES the inventory against the model**
  and says what is missing, stale or invalid. The judge has its own tests
  (`scripts/tests/test_check_source_roots.py`), because a rule inside a
  `doLast` block cannot be tested without breaking the build on purpose.
- **The split of the facts.** The loader owns what the FILE says (format,
  duplicates, existence, ownership, path format); the judge owns what the
  BUILD says (a module nobody mapped, a production source set nobody wrote
  down, a root that does not hold the code the build compiles, a module that
  no longer exists). Python does not parse the Gradle configuration: the
  model comes from the build, as a file.
- **The model is collected after every build script has run.** A source set
  can be created by another module's script (`jvmDev` is), so the model is
  read at `gradle.projectsEvaluated`, and the task action only writes what
  it was given — the configuration cache stays usable.
- **The hot path stays fast.** The selector reads the inventory at import
  time and never runs Gradle; the model is written by the build and read by
  the judge.
- **A build file is a build file at any depth, and only a build file.**
  `build.gradle.kts` and `settings.gradle.kts` are matched by name wherever
  they sit. The build AREAS are matched with their trailing slash
  (`gradle/`, `build-logic/`), and the build files at the repository root
  (`gradlew`, `gradle.properties`) are matched exactly — `gradlew-wrapper`
  and `gradle.properties.backup` are not the files they look like.
- **The selection does not change.** The modules whose production code the
  selector does not map yet (`desktopApp`, `adr-cli`, `import-cli`,
  `detekt-rules`, `tools/unwritten-properties`, `tools`, `pro`) stay
  out: adding a root changes WHICH tests a change selects, and that decision
  belongs to #3285.

## Rationale

- **A rule cannot be checked against the build.** "A source set whose name ends
  in `Main` is production" covered the platforms of today and said nothing
  about a module the rule never reached — and nothing about a platform that
  appears tomorrow. A file can be compared with the build, and a comparison
  that fails says so.
- **A convention is not a correspondence.** The rule `<module>/src/<source
  set>` said which directory a source set lives in — it did not say that the
  build compiles the code from there. The build knows its own source
  directories, and a root that does not hold them is a root the map reads
  and the build does not use.
- **The failure mode of a stale inventory is narrow.** A root that is not in
  the inventory is a directory the map does not read: the change selects
  fewer tests and reports green. So the inventory is checked in CI, and the
  check is a gate of its own.
- **The model is a report, the judge is the rule.** A rule inside a
  `doLast` block can only be seen by breaking the build on purpose. The
  judge is a script with a test suite, and the report it reads is written by
  a task that touches nothing at execution time — so the configuration cache
  stays usable.
- **The contract is the thing to protect.** The selection over every tracked
  file of the repository is identical before and after: the only differences
  are the look-alikes that stopped being build files and the paths of source
  sets that do not exist. A path under a source set that does not exist is
  not production code of anything, and the old rule covered it by name alone.

## Consequences

- `READ_TREES` (a constant nothing read) and `_reads_changed_tree()` (a
  function with no caller) are gone, and the deliberate omission of
  `core-database/schemas/` is a comment on the table that decides it.
- A change to a build file — the root's, a module's, the version catalogue's —
  selects the build-file tree instead of nothing.
- The gate lives in two places by hand: a step of the `detekt` job in CI
  (a job with a Gradle home — the static lane has none) and a `gate: …`
  step in `hk.pkl`.
- The inventory is read once per process, and a broken one stops the map with
  exit code 2 instead of an empty selection.
- The model of the build has the shape the build has: a source set per line,
  with its directories and its production flag. A module that declares a
  production source set and compiles it from nowhere is reported with no
  directory, and the inventory does not have to map it.
- The test that says "no production source set of a mapped module is missing"
  compares the inventory with the model of the build, so it needs the model —
  and says where to get it when the model has not been written.
- #3285 owns the canonical inventory. It extends these files (or replaces them
  with the Gradle project model) and decides which of the unmapped modules
  join.
- The map stays narrow where it can be and wide where it must be: the modules
  it does not map select nothing for a change in their production code, and
  that is a known gap, not an accident.

## Links

- Issue #3371 — this work
- Issue #3285 — the canonical source-root inventory
- Issue #3286 — the decision to keep the custom selector
- `docs/decisions/2026-12-04-affected-test-selection-stays-custom.md`
- `scripts/test-impact-map.py` — the selector
- `scripts/src/source_roots.py` — the rules both readers share
- `scripts/check-source-roots.py` — the judge
- `config/source-roots.tsv` — the inventory
- `config/source-roots-excluded.tsv` — the modules the selector does not map
- `scripts/tests/test_test_impact_map.py` — the tests of the selector
- `scripts/tests/test_check_source_roots.py` — the tests of the judge
