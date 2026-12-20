---
title: "The coverage task list is checked against the live build model"
date: 2026-12-19
status: accepted
tags: [build, gradle, coverage, ci, gates]
---

# Context

`check-coverage-task-list.py` reconstructed the coverage denominator from Kotlin
DSL text, source-set path conventions and `koverReport` string literals.
Issue #3724 asks each gate to use its actual source of truth.

# Idea

Check the report's live task dependencies and the project dependency model.
Reuse the source roots model already used by the affected-test selector.

# Decision

`verifyCoverageTaskList` reads the report's declared tasks, follows same-project
lifecycle dependencies to enabled `Test` tasks and traverses declared project
dependencies starting with measured projects and Android applications. Kover's
synthetic configurations are excluded from that traversal. The settings plugin's
`skipProjects` property supplies coverage exclusions. The existing source roots
collector supplies test roots, including conditional projects and explicit roles.
The verification task receives values and file inputs, and runs without
instrumenting application tests.

Each required JVM test task in the denominator must be reached. Test tasks that
share the same compiled test directories are examined together: a task with a
restricted test-name filter (such as `archTest`) cannot replace the regular task
of that suite. Android host and JVM suites compile to different directories and
both must be measured. The XML report itself must be enabled. When the settings
include `:pro`, `koverReport` depends on `:pro:testDebugUnitTest`, so the Pro
classes and their suite enter the measurement together. The Free build has no
Pro test dependency. The integration controls verify both configurations and
reject an omitted Pro suite.

The coverage contract step in static CI runs the Gradle task as well as the
remaining Python policy checks. The existing toolchain lane also verifies the
task list for build-only integration PRs. The local source roots step invokes the two
Gradle verifiers together. The old textual coverage task-list reader is removed.
The coverage floor declaration, external test-root declaration, test population
and timeout policies remain in their existing owners. The script tooling audit
records each candidate's callers, tests and ownership.

# Rationale

A missing report dependency or missing enabled test task must be visible to the
measurement gate. The model includes plugin-created Android tasks and Kotlin
source sets that were invisible to a string scan. The existing source-root
inventory remains the only root contract. Its optional conditional-directory
exclusion records the Android pro overlay, which AGP attaches to `main` only
when `:pro` is present. The judge checks the exact path against both live
builds and reports the exclusion. The affected-test selector still reads the
original mapped root, and the pro CI leg continues to compile the overlay.
The other gates compare declarations or external orchestration that cannot be recovered from the live task model.

# Consequences

The verifier has no cacheable output; it checks the current model on every run.
Configuration Cache carries the model between runs and no instrumented test
population or coverage floor has changed. The CI static job provisions Gradle
and the Android SDK to retain the existing enforcement boundary; the local check
reuses an existing Gradle invocation.

# Links

- Issue #3724
- `2026-10-23-a-population-is-a-name.md`
- `build.gradle.kts`, `settings.gradle.kts`, `scripts/tests/test_check_coverage_task_list.py`
