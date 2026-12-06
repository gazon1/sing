---
title: The collector reads the Java directories of a module and refuses what it cannot map
status: accepted
date: 2026-12-07
tags: [tooling, testing, gates]
doesNotSupersede: 2026-12-06-the-collector-is-checked-against-source-set-fixtures
---

# The collector reads the Java directories and refuses what it cannot map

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
4. **A Java source set the Kotlin model does not have was skipped in
   silence.** The Java plugin can hold a source set that the Kotlin
   extension knows nothing about — a module whose Kotlin plugin does not
   mirror the Java source sets. The collector merged such a source set
   into nothing, and the model did not name it, and the build compiled
   its code anyway.

## Idea

Read the Java directories from the Java plugin, refuse what the collector
cannot map by name, and make the roles file a contract in both directions.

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
- **A Java source set the Kotlin model does not have is a build failure,
  by name, when it holds sources.** The collector reads the Java source
  sets of a module, and a source set that is not in the Kotlin model is a
  source set of ANOTHER model: it is not merged into anything. When such a
  source set holds sources, the build compiles code the model does not
  name — so the build stops, and the message names the module, the source
  set and the files. A source set that holds NOTHING is not a hole: there
  is no code in it to miss. Carrying such a source set is a decision of
  its own — its role, production or test, has to be written down, the way
  the role of a custom compilation is.
- **The unknown Java source set is a fixture.** A module that applies the
  Java plugin next to the Kotlin Multiplatform plugin holds a Java source
  set the Kotlin model does not carry, and it is built behind
  `-PsourceRootsFixtures=javasonly`: the build has to fail with the source
  set named. It is a MULTIPLATFORM module on purpose: the Kotlin JVM
  plugin MIRRORS the source sets of the Java plugin into its own model, so
  a Java source set of a JVM module becomes a Kotlin compilation — and a
  compilation whose role nobody wrote down is refused by name already. The
  case the collector cannot see is the one where the mirror does not
  happen.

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
- **An unknown source set that holds code is a hole, and a hole in the
  inventory is a SMALLER selection.** The inventory is what the selector
  reads; a source set the model does not name is code the selector stops
  seeing, and the failure of that is a green build, not a red one. The
  failure has to be raised where the gap is made.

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
- **A Java source set outside the Kotlin model stops the build.** The
  collector names the module, the source set and the files it holds, and
  the reader is told to give the source set a role in the model or to
  remove its sources.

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
- `scripts/source-roots-fixtures/javasonly/` — the fixture of the Java source set the Kotlin model does not have
- `scripts/tests/test_source_roots_fixtures.py` — the builds that have to fail
