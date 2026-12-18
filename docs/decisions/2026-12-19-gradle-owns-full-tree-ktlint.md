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

Plugin intermediate errors serialize absolute file paths, and formatting rewrites
inputs. Their reports and intermediate results are checkout-local, so those tasks
opt out of the Build Cache while retaining Configuration Cache and up-to-date
checks. Nested editorconfigs are declared as inputs alongside the plugin's existing
ancestor editorconfig discovery. A change in the Git path membership invalidates
the incremental input set: the plugin otherwise retains a finding for a deleted
source when there is no file left to analyse. The formatter reruns the current partition on content changes so all remaining
findings are reported. In version 15.0.1 its local snapshot can retain files
that still exist but have been ignored by Git. The task clears that snapshot
after its up-to-date predicate reads it, so the worker only formats the
current selected sources. The membership controls exercise both failures.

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
