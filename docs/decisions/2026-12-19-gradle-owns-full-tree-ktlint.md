---
title: "Gradle owns full-tree ktlint, the CLI checks explicit files"
date: 2026-12-19
status: accepted
tags: [build, gradle, tooling, hooks, ci]
---

# Context

The same CLI adapter handled a full repository sweep, autofix and the pre-commit
path list. Issue #3723 asks for a maintained Gradle integration while preserving
the staged and changed-file selection contracts.

# Idea

Use the ktlint Gradle plugin for full-tree tasks and retain its engine version
and editorconfig from the existing CLI policy.

# Decision

`org.jlleitschuh.gradle.ktlint` 15.0.1 is applied to the projects by the root
build. The ktlint engine pin is read from `mise.toml` (1.8.0). The application's
Kotlin dependency resolution rules exclude `ktlint*` configurations so that the
engine uses the Kotlin compiler it was built against. The upstream 15.0.1
README lists Kotlin JVM, Android, Multiplatform and JS support, with Gradle
8.5, Kotlin 1.9 and AGP 4.2.2 as minimums; the release includes a fix for
projects without the Java plugin. The actual repository pins are Gradle 9.9.4,
Kotlin 2.5.0 and AGP 9.4.1 (the issue was written against different Kotlin/AGP
pins). Functional verification uses this repository build.

Both the plugin marker and implementation are published on the Gradle Plugin
Portal. Maven Central and its Google mirror return 404 for these coordinates.
This adds a portal dependency beyond the JDK decision in
`2026-12-17-the-build-needs-one-jdk-not-a-portal-plugin.md`: a cold CI runner
failed to resolve the marker on 2026-12-20 even though the portal later returned
HTTP 200. Settings resolve the marker's sole dependency,
`org.jlleitschuh.gradle:ktlint-gradle`, directly with the requested catalog version.
The portal still hosts that implementation and cold resolution is part of CI.

A default plugin source-set sweep omits standalone builds, inactive conditional
modules and some fixtures, and can request generated Compose sources. The
plugin check/format source API receives Git's tracked and non-ignored untracked
Kotlin files, partitioned by their deepest active project directory. The plugin's
Kotlin script task in each project handles its whole partition (both `.kt` and
`.kts`); the default source-set tasks have empty inputs. A project-qualified
format command operates on that partition only.

`hk` still supplies the staged paths to `scripts/ktlint-files.py`. The same adapter
checks the existing `lint-changed.py` selection and never enumerates the tree.

# Rationale

The maintained plugin owns the execution, engine and reporting. The source
collection is the repository's policy, expressed through a lazy Gradle provider.
This preserves coverage of a Git-selected tree including fixtures, without
building generated sources or running a formatter twice on overlapping roots.
The plugin baseline is rejected because the CLI policy has no baseline.

The local Gradle Build Cache is `rootDir/build-cache`, ignored by Git. It belongs
to the worktree even when the Gradle user home shares dependency and wrapper
caches. Plugin intermediate errors serialize absolute file paths. The check
worker therefore declares the selected files with absolute path sensitivity,
and report tasks declare their project directory as an input. This also prevents
restoration of old paths if the worktree is moved. Nested editorconfig files must
retain their location in the fingerprint: moving the same bytes between two
directories can change which source files a rule applies to. Both check and
format workers re-evaluate their partition on input changes, including membership
changes. The plugin otherwise retains a finding for a deleted source when there
is no file left to analyse.

`runKtlintFormatOver*` rewrites source inputs while its declared output is the
serialized error file. A cache hit would restore that file without applying the
edits, so format workers opt out of the Build Cache even in one worktree. Check
workers, reporter loading, and check/format report tasks may restore their
declared outputs. The controls remove task outputs to exercise `FROM-CACHE` and
verify that cached findings still fail the report. In version 15.0.1 the format snapshot can retain files
that still exist but have been ignored by Git. The task clears that snapshot
after its up-to-date predicate reads it, so the worker only formats the
current selected sources. The membership controls exercise both failures. The
baseline contract is checked after module configuration, including custom paths.

# Consequences

`just ktlint`, `just ktlint-fix`, the full local formatting gate, CI formatting
and autofix now use `ktlintCheck` or `ktlintFormat`. The standalone binary remains
installed for explicitly scoped checks. The same version and editorconfig govern
both paths. No detekt configuration changes.

# Links

- Issue #3723
- [ktlint-gradle v15.0.1](https://github.com/JLLeitschuh/ktlint-gradle/tree/v15.0.1)
- `2026-11-02-ktlint-cli-replaces-the-detekt-formatting-layer.md`
- `build.gradle.kts`, `scripts/ktlint-files.py`, `scripts/tests/test_check_sh_format_step.py`
