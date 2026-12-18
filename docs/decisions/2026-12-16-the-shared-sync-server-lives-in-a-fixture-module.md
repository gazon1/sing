---
title: "The shared sync server lives in a fixture module, not in a source set of the application"
date: 2026-12-16
status: accepted
tags: [test, fixtures, modules, sync]
issue: "#2686"
---

# The shared sync server lives in a fixture module, not in a source set of the application

## Context

`SharedSyncServer` is a `SyncApiClient` — an implementation of the production port —
with an event log, an idempotency cache and a profile table. It was in
`shared/src/commonMain/kotlin/com/singularity/todo/test/fakes/`, so it was compiled
into every artefact of the application: the Android app, the desktop app and the MCP
server.

That is a leak with two edges. A release binary that carries a fake sync server is a
release binary in which production code can reach the fake — and the fake's own
mutable state is a piece of state no user asked for. The review of PR #2569 flagged
the fake specifically, and #2686 asked for it to leave the shipped artefacts.

Two test modules need the server: `:shared`'s own JVM tests (the merge, the profile
table and the self-check) and `:desktopApp`'s JVM tests (the two-instance harness,
which is the carrier of the sync scenarios). So the fixture cannot simply move into
one module's test source set — the other one has to reach it.

## Idea

A fixture that more than one module needs lives in a module of its own, and the two
test modules depend on it from their test source sets. The shipped artefacts depend
on nothing.

## Decision

**`:shared-test-fixtures` is a module, and the shared sync server lives in it.**

- The module is a plain JVM module (`kotlin("jvm")`, toolchain 21). It depends on
  `:shared` — the fake speaks the production sync contract, and a double that speaks a
  copy of the contract is a double nothing can check — and on `:core-database`, whose
  `SyncOutboxEntity` the fake reads when it answers a push.
- `:shared`'s `jvmTest` and `:desktopApp`'s `test` source sets depend on the module.
  Neither shipped artefact does: the dependency is declared in a test source set, and
  no production source set of either module names the fixture.
- The **package name is unchanged** (`com.singularity.todo.test.fakes`), so the
  imports of the tests that use the fixture are the imports they were.
- The fixture is the only inhabitant of the module for now. The module exists for the
  *boundary*, not for the file: the next fixture that two modules need moves in too.
- The gate is a source-set gate, not an artefact inspection:
  `SharedSyncServerStaysOutOfShippedArtefactsTest` reads the production source sets of
  the shipped modules and refuses a declaration of the fixture in any of them. It also
  asserts that it FOUND the fixture in the fixture module — a gate that passes because
  it read nothing is the failure mode this class is written against.

## Rationale

The source set of `:shared` was the obvious home and it is the one that does not work.

**The Kotlin Multiplatform plugin does not publish a consumable test-fixtures variant
out of this module.** Measured, not inferred:

1. A source set named `testFixtures` in `:shared` is *folded into the test compilation
   of the target*: the plugin reports "Kotlin Source Set 'testFixtures' is included to
   'test' compilation of 'jvm' target". It never becomes a variant of its own.
2. `dependsOn(commonMain)` is refused outright — "can't depend on 'commonMain' as they
   are from different Source Set Trees" — and the source roots collector refuses it
   too: "commonMain — production (main) and test (test) — a source set is either
   production code or test code, and the inventory has one flag for it".
3. With the source set in place, `:desktopApp`'s test compile classpath did **not**
   contain `SharedSyncServer`: the cross-project consumer resolves the production
   variant and nothing else. The compile failed with "Unresolved reference
   'SharedSyncServer'".

The JVM `java-test-fixtures` plugin is not the answer either: it is a plugin of the
`java` plugin, and `:shared` is an Android Multiplatform library — the mechanism the
JVM world offers does not reach a KMP project whose consumers are a JVM project and an
Android application.

A module is the configuration Gradle itself documents for fixtures that more than one
project needs, and the dependency graph is one-way in the *task* graph: the fixture
module compiles against `:shared`'s production jar, and `:shared`'s own tests compile
against the fixture module's jar. No task depends on itself. Gradle resolves it
without complaint, and the build says so rather than leaving it to be assumed.

The alternative — leaving the fake where it is and pretending the leak is acceptable —
was refused: the leak is the defect #2686 is about.

## Consequences

- The Android, desktop and MCP artefacts no longer carry the fake sync server, and the
  gate says so on every run.
- The fixture module is excluded from the coverage scope (`skipProjects`), because a
  double is not application code: the report would score it 0% while the reader
  assumes the app is measured.
- The source roots selector does not map the new module — it is excluded by decision
  (`config/source-roots-excluded.tsv`), like the other tooling modules.
- The fixture carries two findings that `:shared`'s baseline used to hold: a redundant
  `suspend` on the server's own `testConnection` and an `else` branch in a `when` over
  a sealed class. Both are fixed rather than re-baselined — a new module with a
  baseline is a new place where findings go to die.
- The finding for #3554: **the built-in KMP test-fixtures mechanism does not support
  the cross-project consumers this repository has.** A fixture that more than one
  module needs needs a module.

## Links

- Issue #2686, #3554, #3553
- ADR `2026-09-09-preview-with-koin-helper` — the decision that put the fakes in
  `commonMain` in the first place, and the one this narrows
- `shared-test-fixtures/build.gradle.kts`
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/SharedSyncServerStaysOutOfShippedArtefactsTest.kt`
