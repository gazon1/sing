---
title: The collector reads the Java directories of a module and refuses an ambiguous classification
status: accepted
date: 2026-12-07
tags: [tooling, testing, gates]
doesNotSupersede: 2026-12-06-the-collector-is-checked-against-source-set-fixtures
---

# The collector reads the Java directories and refuses an ambiguity

## Context

The collector of the source roots decides what production code is by reading
the source model of the build. Three things about that model were not
settled, and the review of #3381 named all three.

1. **The Java directories of a JVM module.** The collector read the
   Kotlin source directories of every source set. A Kotlin/JVM module can
   hold `src/main/java/` and `src/test/java/` as well, and those
   directories are compiled — the module ships them. The build model the
   collector produced therefore said "this source set is compiled from
   `src/main/kotlin`" and stayed silent about `src/main/java`, and the
   inventory that follows from it could not name a Java root.
2. **The classification of a source set was a SET, and a set cannot be
   checked.** Production source sets and test source sets were two sets,
   and nothing said that they do not intersect. A source set that is in
   both — a test compilation that depends on a production one, so that the
   test code sees the production code — was silently production, because
   the flag asked production first.
3. **The roles of the custom compilations were written down but never
   checked from the other side.** The collector refused a custom
   compilation nobody had classified — that was checked. The opposite was
   not: a record for a compilation or a module that no longer existed
   stayed in the file, and the file was the allowlist of the collector.

## Idea

Read the Java directories from the Java plugin, refuse an ambiguous
classification by name, and make the roles file a contract in both
directions.

## Decision

- **The Java directories are read from the Java plugin, and merged with
  the Kotlin directories of the SAME source set.** A source set is one
  entry of the model: it is compiled from `src/main/kotlin` AND from
  `src/main/java`, and the model says so in one line. The Java
  directories are not a second entity — they belong to the same
  production or test compilation, and a separate entity would be a
  second place where the same question is answered.
- **The Java plugin is the source of truth for them, not the Kotlin
  plugin's mirroring.** A Kotlin/JVM build MIRRORS the Java directories
  of a source set into its Kotlin source set, so the model would carry
  them anyway; the explicit read is what makes the answer the Java
  plugin's answer and not a side effect of another plugin's. The
  mirroring is a property of the Kotlin plugin, and a property of
  another plugin is not a contract of this repository.
- **Android modules are not read through the Java plugin.** AGP has its
  own source model, and the collector reads it through the variants; the
  two answers would be two answers to the same question.
- **An ambiguous classification is a build failure, by name.** Production
  and test source sets are MAPS — source set to the compilations that
  hold it — and their intersection is refused: the failure names the
  module, the source set and the compilations on both sides. The
  check runs BEFORE the metadata check, because an ambiguous source set
  makes the metadata answer meaningless.
- **The roles file is a contract in BOTH directions.** Every custom
  compilation of the build has exactly one role; a record for a
  compilation the build does not have, or for a module the build does
  not have, is a stale record and a failure; an empty module or an empty
  compilation is a failure. The one exception is a module that is not in
  THIS build but whose directory is in the checkout — a module behind a
  flag, which the build that has it judges.
- **The ambiguity is a fixture.** A module whose test compilation depends
  on a production one — `test.defaultSourceSet.dependsOn(ambiguous.defaultSourceSet)` —
  is built behind `-PsourceRootsFixtures=ambiguous`, and the build has to
  fail with the source set named.

## Rationale

- **A model that is incomplete is a map that is narrower than the
  build.** The Java directories are compiled, so the code in them can
  break a test; a model that does not name them is a model that says the
  code does not exist.
- **A silent priority is a silent decision.** "Production first" turns a
  contradiction into an answer that nobody wrote down and nobody chose.
  The failure says what contradicts what, and a build that stops is a
  build that says so.
- **An allowlist that is only checked in one direction rots.** A record
  for a compilation that is gone is a record that says something false
  about the build, and the file that is supposed to describe the build
  cannot describe a build that no longer exists.
- **A dependency between compilations is the real shape of the
  ambiguity.** The fixture does not fake the contradiction: it builds a
  module whose test code sees the production code, which is what a
  shared-source-set module does.
- **The Kotlin plugin's mirroring is a fact about another plugin.**
  Relying on it would make this repository's model correct by accident,
  and an upgrade of that plugin could change the answer silently.

## Consequences

- **A JVM source set can carry Java directories in the model**, and the
  inventory can name a Java root: the fixture carries
  `src/main/java-extra` and the expectation says so.
- **The model of a source set keeps ONE line.** The Java and the Kotlin
  directories of that source set are the directories of that source set,
  comma-separated, as before.
- **The collector stops instead of guessing.** A source set that is both
  production and test stops the build, and the message names the module,
  the source set and the compilations.
- **The roles file cannot keep stale records.** Adding a compilation is a
  decision with a file to write it in; REMOVING one is a decision too.
- **The fixture lane grows by one build.** The ordinary fixture build and
  the negative builds stay separate: one Gradle invocation for the build
  that has to succeed, and one per scenario that has to fail.

## Links

- Issue #3371 — the inventory and the gate this work builds on
- PR #3381 — the pull request this work continues
- `docs/decisions/2026-12-05-the-selector-reads-its-source-roots-from-one-inventory.md` —
  the inventory, the judge and the model
- `docs/decisions/2026-12-06-the-collector-is-checked-against-source-set-fixtures.md` —
  the fixtures of the collector and the roles file
- `build.gradle.kts` — the collector
- `config/source-roots-compilations.tsv` — the roles of the custom compilations
- `scripts/source-roots-fixtures/ambiguous/` — the fixture of the contradiction
- `scripts/source-roots-fixtures/jvm/` — the Java/Kotlin fixture
- `scripts/tests/test_source_roots_fixtures.py` — the builds that have to fail
