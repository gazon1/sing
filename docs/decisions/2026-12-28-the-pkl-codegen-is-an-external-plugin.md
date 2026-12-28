---
title: "The reusable Pkl/KMP integration is owned by an external repository, and this repository owns the AppConfig policy"
date: 2026-12-28
status: accepted
tags: ["build", "pkl", "gradle", "architecture"]
issue: 4100
---

# The reusable Pkl/KMP integration is owned by an external repository, and this repository owns the AppConfig policy

## Context

The Pkl integration of the application configuration was extracted from
`shared/build.gradle.kts` into a plugin of this repository
(`build-logic/pkl`, the plugin id `singularity.pkl`, ADR
[`2026-12-20-the-pkl-codegen-is-a-gradle-plugin.md`](2026-12-20-the-pkl-codegen-is-a-gradle-plugin.md)).
The extraction was right about the SHAPE — a plugin, applied by id, with the
tasks, their inputs and their outputs declared in one place — and it left one
question open: who owns the plugin itself.

An included build has a price. The plugin cannot be applied by another
repository, so a second project that wants the same integration copies it or
asks for a publication; the copy drifts, and the publication is a release
obligation of the application repository. The integration is not application
code: it is a Gradle/Pkl adapter, and the adapter is useful to anyone who
writes a Kotlin Multiplatform module with a Pkl configuration.

Two things had to be true before the ownership could move:

- **The dependency has to be reproducible.** A coordinate that is a branch, or
  a floating version, is a build that resolves a different artifact than the
  one that was verified — on a good day and on a bad day.
- **The candidate had a defect.** The first version of the external plugin
  snapshotted `kotlin.sourceSets.names` when the plugin was applied, so a
  source set that was declared AFTER the Pkl registration was never registered
  — and the generated Kotlin of `commonMain` never reached the target that
  came second.

The upstream fix (gazon1/pkl-kotlin-gradle-plugin `b8b9318`, released as
`v0.1.1`) discovers the source sets lazily, through
`kotlin.sourceSets.configureEach`, and carries a regression test for the case
that failed: the Pkl registration comes first, `kotlin { jvm() }` comes second.

## Idea

- Keep the external plugin as the ONE implementation of the reusable
  integration, and consume it under an immutable release tag.
- Keep everything that is about the APPLICATION in this repository: the
  AppConfig schema, the allowlist of the approved environment, the checkout's
  own file, the policy fixtures and their expectations, and the release gate.
- Delete the in-repository implementation instead of keeping it as a fallback:
  two implementations of one integration are two answers to the question
  "what may this read".

## Decision

The Pkl codegen plugin of this repository is `dev.gazon1.pkl-kmp`, resolved
from JitPack under the coordinate
`com.github.gazon1:pkl-kotlin-gradle-plugin:v0.1.1` — an immutable release
tag of `gazon1/pkl-kotlin-gradle-plugin` (commit `eb9c3a5`), verified in
[#4101](https://github.com/gazon1/sing/issues/4101).

The version lives in `gradle.properties` (`pklKmpPluginVersion`), like every
other build-plugin version of this repository (ADR
[`2026-12-17-one-version-one-place.md`](2026-12-17-one-version-one-place.md)),
and JitPack is fenced with `exclusiveContent`, so the plugin is resolved from
JitPack and from nowhere else.

The application half is translated, not reimplemented:

- the allowlist (`config/app-config/approved-environment.tsv`) stays the
  declaration of what the evaluation may read, and the build script turns it
  into the plugin's `environment` map — including the refusal of a variable
  classified as a `secret`, which happens in THIS repository, before the
  plugin learns that the name exists;
- the checkout's own file stays the fallback of the environment, and the
  plugin owns the channel: the environment wins, the file answers for an
  absent or empty variable, and the values are trimmed;
- the policy fixtures stay the fixtures of this repository, and their
  expectations move into a manifest (`scenarios.json`) that the plugin's
  fixture runner reads;
- the release gate (`checkProductionAppConfig`) stays ordinary build logic in
  `shared/build.gradle.kts`, and it depends on the task that publishes the
  evaluated configuration.

The tasks of the deleted plugin (`evaluateAppConfig`,
`generateAppConfigValues`) are gone with it: the external plugin publishes the
evaluation, the types and the values in ONE task (`generateAppConfig`), and a
second task that does the same work is a second answer to the same question.
The names that the CI, the hooks and the scripts use — `generateAppConfig` and
`checkAppConfigPolicy` — are the names of the external plugin, and they did
not change.

## Rationale

- **The integration is reusable, and a copy of it is not.** The plugin is the
  part of the pipeline that is about Gradle and Pkl, and nothing about it is
  about the application. The application part — the schema, the approved
  inputs, the release rules — stays here, where it is reviewed.
- **An immutable tag is a promise the build can keep.** The verified artifact
  and the consumed artifact are the same bytes, and a reader of the build can
  name them.
- **The policy has exactly one owner.** The allowlist, the classification and
  the fixtures are read by the plugin and enforced by the fixtures; the plugin
  enforces the shape of the values. Two rules in two places would be two
  answers, and the fixtures would only prove one of them.

## Consequences

- `build-logic/pkl` is deleted, and with it the bridge task `:pklPluginTest`,
  the included build in `settings.gradle.kts`, and the suite of the plugin. The
  suite of the external plugin lives in the external repository, and it runs
  against a real Kotlin Multiplatform project and the real Pkl tools.
- The plugin is now a DEPENDENCY of the build: a change of the build that
  touches the Pkl integration is a change of the coordinate, and the release
  tag is the thing that is bumped.
- The JitPack repository is reachable from the build. A build that cannot
  reach it cannot resolve the plugin — the same failure mode as any other
  dependency of the build.
- **The plugin takes a LEASE on the outputs it publishes.** A second Gradle
  invocation in the same checkout refuses to publish while the first one
  holds the lease, and says so in the message. The in-repository plugin had
  no such lease, and two concurrent builds raced for the same directory. A
  checkout that runs two builds at once now waits for the first one instead
  of racing it — a refusal with a message, not a corrupted output.
- Two tasks of the local plugin are gone, and the scripts that named them are
  updated: the fingerprint of the approved environment now reads the outcome
  of the evaluation task of the external plugin.

## Links

- [#4100](https://github.com/gazon1/sing/issues/4100) — the epic
- [#4101](https://github.com/gazon1/sing/issues/4101) — the readiness gate of the dependency
- [#4102](https://github.com/gazon1/sing/issues/4102) — the migration of the consumer
- [#4103](https://github.com/gazon1/sing/issues/4103) — the removal of the in-repository implementation
- `gazon1/pkl-kotlin-gradle-plugin` — the external plugin (`v0.1.1`)
- `docs/architecture/pkl-codegen-plugin.md` — the architecture of the integration
- `docs/decisions/2026-12-20-the-pkl-codegen-is-a-gradle-plugin.md` — the extraction into a plugin
- `docs/decisions/2026-12-16-the-pkl-app-config-boundary.md` — the boundary of the configuration

## Supplement (2026-12-28) — the allowlist is gone

The decision above translated the allowlist of the approved environment into
the plugin's `environment` map, and kept the classification of the variables
here, in this repository. That half is no longer the decision: the allowlist
(`config/app-config/approved-environment.tsv`), its parser, its fingerprint and
its gate are deleted, and the environment inputs are declared explicitly — the
six names and the key of the checkout's own file each of them falls back to,
in the build script of the module that owns the configuration.

The ownership split is unchanged: the plugin owns the reusable integration and
the guards it has (the sanitized environment, the refusal of a secret-shaped
value, the redacted diagnostics, the values as inputs of the task), and this
repository owns the schema and the declaration of the inputs. What is gone is
the second policy: the safety of the inputs comes from the explicit contract
of what is passed, and not from a homemade classification of the environment
variables.

The decision that says so is ADR
[`2026-12-28-the-appconfig-environment-inputs-are-declared-explicitly.md`](2026-12-28-the-appconfig-environment-inputs-are-declared-explicitly.md).
