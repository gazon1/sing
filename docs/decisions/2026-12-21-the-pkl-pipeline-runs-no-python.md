---
title: "The Pkl pipeline runs the official CLI and nothing else: no Python in the build"
date: 2026-12-21
status: accepted
tags: ["build", "pkl", "gradle", "architecture", "security"]
issue: 3841
---

# The Pkl pipeline runs the official CLI and nothing else: no Python in the build

## Context

The Pkl codegen plugin (#3798) runs the pipeline of the application
configuration: it generates the Kotlin types, evaluates the root module into
JSON, turns the evaluated module into Kotlin values and proves the policy
against the fixtures. The plugin was the extraction of that pipeline from
`shared/build.gradle.kts`, and it kept the **shape** of the old pipeline: the
tasks ran three Python scripts — `scripts/evaluate-app-config.py`,
`scripts/app-config-values.py` and `scripts/check-app-config-policy.py` — and
the DSL named them (`policy`, `valuesAdapter`, `policyCheck`).

Three problems came with that shape.

- **The build needed Python.** The plugin could not evaluate a Pkl module,
  check a policy or carry a value without an interpreter that the plugin does
  not control, does not version and does not put on any classpath. A build
  that needs `python3` in the `PATH` is a build that fails on a machine that
  has none, and the failure says nothing about the configuration.
- **The policy was in two places.** The Python script held the rules — what
  the evaluation may read, what it must refuse — and the plugin held the
  inputs, the flags and the wiring. The rules and the machinery that applies
  them were two programs in two languages, and a change of one was not a
  change of the other: the plugin could declare an input the script never read
  (or the other way round), and nothing said so.
- **The toolchain was implicit.** The evaluation ran with whatever `java` the
  machine had, and the JDK was not an input of the tasks: a build cache entry
  produced by one JDK was served to a build that ran with another one, and the
  result was called reproducible on the strength of a version number.

The Python was also the only part of the pipeline that was never a Gradle
task: it ran between the tasks, wrote into the output directory by itself and
left the atomicity of the publication to chance.

## Idea

- The plugin owns the policy, the value channel and the check of the generated
  tree — in Kotlin, in the same build, in the same process model as the tasks.
- The **official Pkl CLI** is the only program the pipeline runs: the
  evaluator (`org.pkl.cli.Main`) and the official Kotlin code generator
  (`org.pkl.codegen.kotlin.Main`).
- The JVM is chosen **explicitly**, through the toolchain service of Gradle,
  and its **identity** — the vendor and the version — is an input of the tasks
  that run the tools.
- Everything that can change the result is a declared input, and nothing that
  cannot change it is.

## Decision

- **The three Python scripts are gone**, and so are their unit tests. Their
  coverage moved to the plugin: the policy and the value channel have Kotlin
  unit tests, and the scenarios of the policy check run against the fixtures of
  the repository through the plugin itself.
- **The DSL lost three properties.** `policy`, `valuesAdapter` and
  `policyCheck` named the deleted scripts, and there is nothing left for them
  to name. `fixtures` now decides whether the policy-check task exists, and the
  values task always exists. This is a change of a **public contract** — the
  DSL of the plugin — and it is the minimal one: the three properties are
  removed rather than deprecated, because a deprecated property that points at
  a file that no longer exists is a property that fails at execution time with
  a message about a missing file.
- **The JVM is chosen through `JavaToolchainService`.** The plugin asks for a
  launcher of the declared version (21 by default, `javaVersion` in the DSL),
  and declares the **identity** of that launcher — `vendor:version` — as an
  input of the tasks that run the tools. The path of the installation is
  `@Internal`: a path is a property of the machine, and a cache entry that
  carries it does not travel to the next machine.
- **The environment of the evaluation is REPLACED, not extended.** The child
  process sees the approved variables and nothing else — no `PATH`, no `HOME`,
  no variable of the shell that started the build.
- **Every task publishes atomically.** Each task writes into its staging
  directory and publishes the result after the work succeeded and the output
  was checked. A failure leaves no output that could be mistaken for a
  complete one, and the output of the build before it is left alone.
- **The independent repository scripts stay.**
  `check-app-config-env-fingerprint.py` and
  `check-app-config-runtime-deps.py` do not run Python FOR the pipeline —
  they run the real Gradle build and read what it did — and they are the gates
  that prove the fingerprint of the approved environment and the isolation of
  the runtime dependencies.

## Rationale

**One policy, one place.** The rules and the machinery that applies them were
two programs; the rules are now methods of the plugin that the tasks call.
There is no second copy of the flags, no second copy of the secret patterns
and no second copy of the value naming — and the policy check proves the rules
that the tasks actually run, because it runs them.

**The official CLI is the evaluator.** Writing an evaluator was never an
option: Pkl's semantics are Pkl's, and a hand-written evaluator would be a
second implementation of a language that already has one.

**The identity of a tool, not its path.** A build cache entry that carries
`/home/somebody/.gradle/jdks/…` does not travel, and one that carries only a
version number does not say enough: two JDKs of the same version are not
necessarily the same tool. The identity — the vendor and the version — is what
the tasks declare, and it is what invalidates the entry when the tool
changes. A full fingerprint of the installation (its digest) is deliberately
NOT used: it would make every cache entry machine-local, and the build cache
exists to be shared.

**A failed build leaves the last good output.** A generation that failed
half-way used to leave a tree that looked complete. The staging directory
costs one directory and removes the whole class of failures.

## Consequences

- **The build needs no Python.** A machine with a JVM and the Pkl tools runs
  the pipeline; the plugin's own suite proves it by running the tasks with a
  `PATH` that has no `python3` in it.
- **The plugin's own suite is the proof.** The tests run the real tools, in a
  real Kotlin Multiplatform project, and they assert on facts: the tasks that
  exist, the inputs they declare, the bytes they write, the cache entries they
  produce and the processes they run.
- **The DSL is smaller.** A consumer that named the scripts says less.
- **The scripts of the repository that survived are the ones that are not the
  pipeline.** The fingerprint gate and the runtime-dependency gate stay Python
  because they are gates of the repository, not stages of the build.
- **The rollback is one revert.** The scripts are in the history of the
  repository, and the plugin before this change names them.

## Links

- #3841 (the toolchain and the inputs), #3798 (the plugin), #3683 (the
  allowlist), #3669 (the invariants of the configuration)
- `build-logic/pkl/` — the plugin and its tests
- `docs/architecture/pkl-codegen-plugin.md` — the reference of the DSL and of
  the guarantees
- `docs/decisions/2026-12-20-the-pkl-codegen-is-a-gradle-plugin.md` — the
  extraction this decision completes
- `docs/decisions/2026-12-16-the-pkl-app-config-boundary.md` — the boundary
  the pipeline implements
