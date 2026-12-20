---
title: Test and coverage conventions live in an included build
date: 2026-12-20
status: accepted
tags: [build, gradle, testing, coverage, tooling]
---

## Context

The live test contracts introduced in PR #3816 and the coverage verifier from
PR #3804 grew the root `build.gradle.kts`. The root script also owns the actual
Android and Kotlin source model, and the test and coverage checks consume that
model. The former `build-logic/README.md` cited Gradle #34896 as an obstacle to
including a convention build. That pull request updates the `actions/stale`
workflow action. A probe on the pinned Gradle 9.9.4 compiled a minimal included
Kotlin DSL convention plugin, configured the Android and JVM compilation task
graphs and executed a task registered by the plugin twice. Its second execution
reused Configuration Cache.

## Idea

Put reusable test configuration, typed verification tasks and result metadata
in the included build. Keep the source-root collector and the adapter to the
pinned Android and Kotlin plugins together, so each compilation is read through
its existing model. Exchange the collected facts during configuration.

## Decision

Register `build-logic` in `pluginManagement` using `includeBuild`. The included
build uses the wrapper's Kotlin DSL plugin and JDK 21. There are three active
precompiled conventions.

- `sing.test-conventions` configures the effective memory and fork budget,
  population mapping, external inputs, XML settings, test cache policy and run
  manifest for individual `Test` tasks.
- `sing.test-verification` registers the build-completion listener and applies
  the test convention. It owns the existing memory, external-input and test
  model verification task registrations once the source roots are collected.
- `sing.coverage-conventions` registers the existing coverage verifier against
  the actual Kover task dependencies and collected test roots.

The included build uses Gradle API types. The root script supplies typed
`TestCompilation` and `AndroidTestSources` facts derived from KGP and AGP.
The included build has no explicit AGP or KGP dependency. The root's
existing versions therefore stay the owners of their model and classpath.

All existing task names, report locations, property names and selection
contracts are preserved. Configuration Cache serializes task inputs and the
build service parameters. Report output locations and task identity remain
owned by the tasks. `WriteTestTaskModel` declares its model input and report
output explicitly and always rewrites the report, as the previous task did.

## Rationale

The real compatibility experiment replaces the unrelated issue link. A
Gradle-only boundary avoids the need to make a second set of plugin-version
and classloader decisions in this extraction. It also lets the included
verification logic consume existing source-root facts without copying the
source-set classification algorithm.

The external path contract and manifest semantics have existing live positive
and negative controls, so the extraction can be checked against the same
fixtures and a byte-for-byte copy of the pre-extraction model. Coverage
continues to consume the real dependency graph and the collected source roots.
Gradle applies invocation init scripts to both builds. The live negative
controls scope their injections to the `singularity-todo` root, preserving
their original target tasks rather than trying to configure the plugin build.

## Consequences

- The root build is reduced by the transferred test and coverage logic and
  retains the adapter and source-root collector.
- The previous prototypes under `build-logic/convention/` are still reference
  code, outside the included build's active source directory.
- New JUnit population verifications, resource parity, Detekt and Room schema
  migrations are separate changes. Python retains its existing CI policy and
  cross-surface comparisons.
- The included build adds a compilation/configuration phase when build logic
  changes. The wrapper and Configuration Cache remain the shared entry points.
  The composite inherits the root worktree-local Build Cache configuration.

## Verification

The migrated free and Pro test-task model and external-input verdict match
those of the parent revision byte for byte. The free coverage verifier and
both source-root inventories pass. The Pro coverage verifier reports
`:pro:testDebugUnitTest` missing from `koverReport` on both revisions.
The test-infrastructure and coverage integration suites pass, including
negative controls and manifest reuse. The free verification invocation
reuses Configuration Cache on its second execution. Android and JVM Desktop
compile successfully in separate invocations with Configuration Cache. The
initial combined compilation lost its Gradle daemon, so the successful
compilations use `--no-parallel --max-workers=1`.

## Links

- [Gradle convention build documentation](https://docs.gradle.org/9.9.4/userguide/sharing_build_logic_between_subprojects.html)
- [Gradle pull request #34896](https://github.com/gradle/gradle/pull/34896)
- #3816, #3804
- [Test infrastructure reads the live Gradle model](2026-12-20-test-infrastructure-reads-the-gradle-model.md)
- [Coverage list reads the build model](2026-12-19-coverage-list-reads-the-build-model.md)
