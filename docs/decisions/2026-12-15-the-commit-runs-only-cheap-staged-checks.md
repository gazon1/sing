---
title: 'The commit runs only cheap staged checks — the module set is Gradle''s, not a git diff''s'
date: 2026-12-15
status: accepted
tags: ['tooling', 'hooks', 'git', 'build']
issue: '#3642'
supersedes: [2026-10-23-the-commit-compiles-what-the-change-reaches, 2026-11-05-the-commit-runs-hk-steps-over-staged-files]
---

# The commit runs only cheap staged checks

## Context

The pre-commit hook ran two hk steps: `ktlint` over the staged Kotlin files, and
`compile-changed` — a Python script that picked the modules a change touches out of a
Git diff and asked Gradle to compile them.

That second step was a second, incomplete build-selection mechanism. A Git diff is
not Gradle's task/dependency/input model and not the Kotlin incremental compiler's
analysis: it can miss a build-logic or dependency effect that Gradle would have
compiled, and it still pays Gradle's configuration cost. Its own input list was
maintained by hand, so a build input that nobody added to it left a stale decision
behind it. And the saving it claimed was never measured: the script existed because
the idea sounded right, not because a number said so.

The repository therefore owned a parallel build system whose only purpose was to
compensate for incremental compilation — and the compensation was paid in Gradle
time anyway, because Gradle still had to configure, resolve and start.

## Idea

Two ways out:

1. Keep the helper and make its selection right — which means reimplementing
   Gradle's inputs, which is the thing that was wrong.
2. Delete the helper, keep the commit cheap, and let Gradle decide what a change
   must compile — in CI and in explicit developer commands, where the answer is
   wanted rather than guessed at commit time.

## Decision

`scripts/compile-changed.py` is deleted, together with its tests, and the `hk.pkl`
pre-commit hook keeps two steps:

- `ktlint` over the staged `*.kt`/`*.kts` — blocking, because it is the formatter
  the repository writes its Kotlin with.
- `rumdl` over the staged `*.md` — **advisory**, which is the policy the
  documentation already stated (`docs/architecture/verification.md`) and the
  implementation did not: findings are printed and the commit goes on. A missing
  `rumdl` is reported as a skip, never as a pass.

No Git-diff-based module selector replaces it. Compilation happens through ordinary
Gradle tasks: in CI, and on demand through the repository's own commands
(`./gw :shared:compileKotlinJvm`, `just tcheck`, `./check.sh`).

## Rationale

Gradle and the Kotlin Gradle Plugin are the only owners of task selection,
incremental compilation and build-cache reuse. A second owner is not a cheaper
build; it is a build whose answers can be wrong in the direction that matters — a
change that breaks a module it never asked Gradle to compile.

The commit hook earns its place by being fast and by judging the staged tree. A
Gradle invocation in a commit is neither: it is the slowest thing in the loop, and
it judges the whole worktree rather than the index.

Advisory markdown lint is the honest reading of the policy. The repository's
documentation has called it opt-in and advisory since it was introduced, and a
blocking step under an advisory label is a gate that surprises the person it
blocks.

## Consequences

- A commit no longer invokes Gradle, `./gw`, Kotlin compilation or
  `compile-changed.py` — the acceptance criterion is now checkable by reading the
  hook's steps.
- A commit that breaks a module is caught by CI, by `./check.sh` or by an explicit
  compile command, not by the commit. That is a real loss of feedback speed, and it
  is the price of not owning a second build model.
- The staged-file selection stays hk's (`glob` + `{{files}}`), so unstaged and
  untracked files are not linted, and paths with spaces or non-ASCII characters
  reach the linter as one argument.
- `2026-10-23-the-commit-compiles-what-the-change-reaches` and
  `2026-11-05-the-commit-runs-hk-steps-over-staged-files` are superseded: the first
  decided that the commit compiles what the change reaches, the second that the
  commit's steps include that compile.

## The measured cost

The saving was measured, not assumed. One representative commit of each kind was
staged in this checkout, and the hook was timed against it — once as the hook is
now, and once with the `compile-changed` step restored, so both numbers come from
the same machine, the same Gradle home and the same tree.

| What the commit carries | Before | After | The removed step |
|---|---|---|---|
| a Kotlin file in `:shared` | 3 m 24 s | 5.5 s | 198 s (`:shared:compileKotlinJvm` + `:shared:compileTestKotlinJvm`) |
| a Markdown file | 1.2 s | 1.1 s | 0.2 s (the change touches no module) |
| a script under `scripts/` | 1.2 s | 1.1 s | 0.2 s (the change touches no module) |
| a document under `docs/` | 1.2 s | 1.1 s | 0.2 s (the change touches no module) |

The Kotlin row is the one the change is about: a commit that carried Kotlin used to
pay a Gradle compilation, and now pays a lint. The other three rows are the honest
half of the story — the helper had already been narrowed to the modules a change
touches, so a commit that carried no Kotlin was already cheap. What the change
removes is the wait, not a wait that was everywhere.

The measurements were taken with the toolchain this repository pins (`hk` 1.23.0,
ktlint 1.8.0, Gradle 9.9.1) on the machine the decision was made on; they are a
record of one checkout, not a promise about every machine.

## Links

- `hk.pkl` — the pre-commit steps
- `scripts/tests/test_pre_commit_hook.py` — the hook's contract
- Issue #3642 (parent #3641)
