---
title: "A version bump is compiled before it merges"
date: 2026-12-17
status: accepted
tags: [ci, dependabot, gradle, kotlin, toolchain]
---

# Context

The previous decision
(`2026-12-17-the-build-is-the-toolchain-check.md`) settled the question of
WHO judges a toolchain combination: the build does. A pair of tools that
cannot work does not compile, and the pins that do compile are the pins the
repository ships.

That decision left the question of WHEN the build runs open, and on the path
that matters most it did not run at all.

A dependabot pull request touches `gradle/libs.versions.toml` or the wrapper.
Neither path was in any path filter of `ci.yml`, so:

- the affected-test selector (`scripts/test-impact-map.py`) was asked "which
  test class can this change break", and a catalogue entry names no test
  class — the answer is an empty selection, and the `quick` lane ran nothing;
- the `android` lane was not selected either, so nothing was compiled;
- the `tests` and `detekt` lanes do not run on a pull request into `dev`.

The result was a pull request whose diff is one line of TOML and behind which
no compiler ever ran. And `.github/workflows/dependabot-auto-merge.yml`
merges a dependabot pull request when the `CI gate` check-run on its head
commit is green — so the gate was green precisely because nothing had been
compiled, and the bump merged unverified.

The compatibility table that used to sit in the catalogue gate
(`DETEKT_KOTLIN_COMPATIBILITY`) had the same shape of problem from the other
side: it was a hand-written copy of a fact that the tools already know. detekt
refuses to run against a Kotlin it was not compiled with, and it says so in
the task. The table could only repeat that fact, and it could only repeat it
until somebody rebuilt the plugin.

# Idea

A version bump is a change like any other: it is compiled, it is analysed, and
its tests run. The compatibility of a set of versions is decided by running
the tools with them, not by a table that somebody has to keep in step with
them.

# Decision

**A pull request that changes the build is compiled, analysed and tested
before it can merge — and the toolchain moves as ONE pull request, so that
the combination is what is checked.**

## The lane

A new job `toolchain` in `.github/workflows/ci.yml`, selected by a new
path filter `build` (`gradle/**`, `gradle.properties`, the root build and
settings scripts, every module's `build.gradle.kts`, `build-logic/**`). It
runs on a pull request into `dev` and does three things:

1. `scripts/build-version-catalog-gate.py` — the versions live in one place.
   A catalogue bump moves the entry and leaves the literal behind (a settings
   script cannot read the catalogue), and the two then disagree about what is
   built.
2. The compile of every module, JVM and Android. The task list is read from
   the module graph the build declares
   (`scripts/changed-modules.py --compile-tasks`), so a module that joins the
   build is compiled without anybody writing its task down.
3. detekt over every module. The analyser is itself compiled against a Kotlin
   version and refuses to run against another one — that refusal is the
   compatibility check, and it carries the analyser's own message.

The lane is READ-ONLY. The `detekt` job cannot serve here: it corrects and
pushes a branch, and a dependabot pull request runs with a read-only token,
so the push would fail and take the verdict with it.

## The suite

The `tests` job runs the fast population on a pull request into `dev` that
changed the build. The affected-test selector cannot see a version bump, and
a library bump is the one change that can break the code at RUN time rather
than at compile time.

## The gate

`ci-gate` requires the success of the `toolchain` lane when the build
changed, and allows it to be skipped when it did not. A green `CI gate` on a
dependabot pull request therefore means: the project compiled with these
versions, the analyser ran with them, the suite ran with them.

## The table

`DETEKT_KOTLIN_COMPATIBILITY` is deleted from
`scripts/build-version-catalog-gate.py`, and the tests that mirrored it are
deleted with it. The gate keeps what no compilation can see — a version
declared in two places — and a positive control: the catalogue must be
readable, because a check that compares against an empty catalogue passes
vacuously.

## Dependabot

The Gradle ecosystem groups the toolchain into one pull request: the Kotlin
plugins, KSP, AGP, the Compose plugin, detekt, Kover, the Koin compiler plugin
and the Gradle wrapper. Dependabot's default is one pull request per
dependency, and one pull request per dependency answers a different question
— "does this one bump work alone" — which is not the question anybody asks
about a toolchain.

# Rationale

**The build is the only evidence that exists.** An AGP that refuses to run on
the pinned Gradle says so at configuration time; a detekt build that refuses
to run on the pinned Kotlin says so in the task; a compiler error inside a
bumped dependency says so in the log. Every one of these is a verdict about
the ACTUAL combination, produced by the tools themselves. A transcribed
upstream table is a copy of what those tools said once.

**The group is what makes the check meaningful.** A pull request per
dependency proves that each bump works on its own, against a base that still
carries the old versions of everything else. The combination is the thing
that has to work, so the combination is the thing that moves.

**The lane is read-only because dependabot's token is.** The `detekt` job
pushes a correction branch, and a pull request from a fork runs with a
read-only token: the push fails, the job fails, and a lane that exists to
judge dependabot's pull requests would have failed on the permission rather
than on the verdict. Nothing in the new lane writes.

**What the gate cannot see, the gate still checks.** A hardcoded
`group:artifact:version` literal compiles, and the library it names is the
version somebody wrote down months ago. That is a question about the
SOURCES of the versions, and the catalogue gate reads the sources.

# Consequences

- A dependabot pull request that changes the build is no longer merged
  unverified: the `CI gate` is green only after the project compiled with
  the new versions.
- A version bump that breaks the build fails on the pull request, with the
  build's own message.
- The `tests` job runs on a pull request into `dev` when the build changed.
  That is minutes of CI that used to be spent on nothing.
- The catalogue gate keeps its source-of-truth checks and loses the
  compatibility table. The detekt↔Kotlin mismatch is now reported by detekt
  itself, in the lane that compiles.
- The dependabot `ignore` for `org.jetbrains.kotlin* >= 2.5.1` stays: it
  keeps a combination that is known not to work out of the proposal list. The
  `toolchain` lane would catch it as well.
- The toolchain moves as one pull request, so a human reads one diff and one
  verdict instead of several.

# Links

- Files: `.github/workflows/ci.yml`, `.github/dependabot.yml`,
  `scripts/changed-modules.py`, `scripts/build-version-catalog-gate.py`,
  `scripts/tests/test_build_version_catalog_gate.py`,
  `scripts/tests/test_changed_modules.py`, `docs/architecture/ci.md`
- Related: `2026-12-17-the-build-is-the-toolchain-check.md`,
  `2026-11-10-the-catalog-owns-the-version.md`
