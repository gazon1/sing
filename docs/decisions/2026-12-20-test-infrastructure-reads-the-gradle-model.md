---
title: "Test infrastructure reads the live Gradle model"
date: 2026-12-20
status: accepted
tags: [build, gradle, testing, gates, ci]
---

## Context

The memory record was read separately by seven module scripts. Two Python
checks also reconstructed test configuration from Kotlin DSL text. They could
miss a task created by a plugin or an override applied to one of two tasks
sharing the same module. Test freshness was inferred from console output and
XML modification times, which did not describe a reused result reliably.

## Idea

Use the configured `Test` objects, compilation outputs, source sets and Gradle
completion events. Keep the declared profiles, test-count floors and
cross-workflow policy in their existing Python readers.

## Decision

- The root build applies the declared module heap to every `Test` and uses the
  recorded fork ceiling for the parallel suites. `verifyTestMemoryBudget`
  checks effective heaps, fork ceilings and the existence of a module budget
  for modules with test sources. The static memory gate still checks the daemon
  declaration, orphaned module keys and Kover floor bindings.
- `externalTestPath` binds the property passed to the test JVM with a named,
  relative-path-sensitive file input of the same task. `externalTestTree`
  binds a filtered tree with its own base directory. `verifyTestExternalInputs`
  checks the effective system properties and rejects unbound absolute input paths outside the declaring
  module. Tests that read files through other means must
  still declare the actual files as task inputs.
- `writeTestTaskModel` exports the actual enabled JVM and Android device test
  tasks, their JUnit locations, filters and source roots to
  `build/test-task-model/model.tsv`. JVM membership follows the classes of
  Kotlin compilations. AGP supplies the variant test sources, and the Android
  `test` lifecycle follows its real dependency tasks. Profile and slow-test
  checks consume the model generated in the same checkout by their gate. The
  profile check also confirms that JVM XML directories are enabled, covered
  by its glob patterns and recognized under the promised task identity.
- `run-manifest.properties` describes the JUnit result, including its real
  task path, command-line test filter, configured filter and selected tags.
  The Gradle completion listener records the latest outcome of each completed
  `Test` task in `build/test-run-outcomes/<project>/<task>.properties`.
  This file is outside the task's result directory and records completion even
  when Gradle skips the task actions or they fail. A freshness check requires a
  successful event in the requested window and a result manifest owned by that
  task, with a matching report directory and manifest hash. An executed result
  must have been written within the event interval.

## Rationale

The build knows what it configured and which task completed. A source-scanning
Python check remains useful for proving that expected test classes are present
in the JUnit reports, including classes that were never selected. XML and the
historical count floor remain independent evidence of what ran.

## Consequences

The local and CI gates generate the model before reading it. The opt-in
`TEST_INFRA_GRADLE=1` controls exercise actual task overrides, Configuration
Cache reuse, command-line filtering, execution outcomes and invalidation by
external source content. The Pro module has an explicit record of the default
heap it already used. Performance harnesses retain the same shared-module
heap. The existing restriction on Test Build Cache reuse remains in force.

## Links

- `2026-10-22-gradle-memory-budget.md`
- `2026-10-05-test-task-external-inputs.md`
- `2026-12-19-coverage-list-reads-the-build-model.md`
- `build.gradle.kts`
- `scripts/tests/test_gradle_test_infrastructure.py`
