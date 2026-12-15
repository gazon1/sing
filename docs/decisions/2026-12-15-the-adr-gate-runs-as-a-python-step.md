---
title: "The ADR gate is a step, not a job"
date: 2026-12-15
status: accepted
tags: [ci, adr, tooling]
issue: "#3538"
---

# The ADR gate is a step, not a job

## Context

The `adr-gate` job in `.github/workflows/ci.yml` was the only place in CI where
the ADR corpus was checked. It ran three things: `singularity-adr validate`
(the corpus gate), `singularity-adr stale` (advisory), and the spec-kit
`adr-ci` workflow (which repeated the corpus gate and validated the OpenSpec
corpus).

Two of those steps needed a toolchain before they could run. The CLI is a
Gradle module, so the job installed it with `./gradlew :adr-cli:installDist`
and needed Java 21 on the runner to match the toolchain; the spec-kit workflow
shelled out to a globally installed `openspec` npm package. The job also
needed its own `specify` install and a `mise` bootstrap - four setup steps
before the first check, on a runner that is not the repository's own.

The job failed on the runner at the install step, and the failure was reported
three steps away from its cause: the pipeline swallowed the status, the binary
was missing, and `singularity-adr validate` failed on its own. The gate that
protects the corpus was red for a reason that had nothing to do with the corpus.

The gate itself is plain Python. `singularity-adr validate` is a wrapper: the
Kotlin CLI locates `scripts/check_adr_status.py` and runs it. The rules - the
status vocabulary per location, the age of an `open` decision, the orphaned
`superseded-by` - live in that script, and they are the same rules the local
hook enforces.

## Idea

A gate that reads the tree does not need a job of its own. The check belongs
where the other tree checks are, and the toolchain it needs should be nothing
at all.

## Decision

**The `adr-gate` job is gone. The corpus gate is a step of the `static` lane,
and it runs the script directly.**

- `.github/workflows/ci.yml` no longer declares the `adr-gate` job, and the
  `adr` path filter in the `changes` job goes with it: a filter that no job
  reads is a second answer to a question nobody asks.
- The `static` lane runs `python3 scripts/check_adr_status.py` next to the ADR
  reference check. Same rules, no Gradle install, no pinned JRE, no npm
  install, no `mise` bootstrap.
- The OpenSpec corpus check stays where it already was: the `static` lane runs
  `npx @fission-ai/openspec validate --all --strict` when the corpus changes.
  The spec-kit `adr-ci` workflow repeated that check and added nothing else
  that CI ran.
- The DIGEST refresh the job performed is not restored: the digest is a
  generated, gitignored file, and the hook that regenerates it runs on every
  write.

## Rationale

The job was a surface, not a guarantee. It bought a redundant toolchain and a
four-step setup for a check that one Python script performs, and it paid that
price on every run that touched an ADR path.

Keeping the check and dropping the job is the difference between removing a
gate and removing a guarantee. The corpus rules do not depend on the CLI: the
CLI is a launcher for them, and the launcher was the fragile part.

The `static` lane is where the other tree checks live, and it runs on every
change to the corpus of the tooling - which is the same trigger the removed
job had, expressed as a filter the `changes` job already computes.

## Consequences

- The ADR corpus is still checked on every pull request that changes the tree
  the check reads. Nothing is lost from the guarantee; the runner cost is a
  Python process instead of a Gradle build.
- The `adr` path filter and the `adr-gate` job are gone from the workflow. The
  recorded CI run in `config/docs/gate-benchmarks.json` still names the job -
  it is a record of a run that happened, and it goes stale by itself.
- `singularity-adr validate` remains the local entry point: it is the same
  script, and it is what the hooks call.
- The ADR stale check that the job ran as advisory is part of the corpus gate
  itself (`check_adr_status.py` refuses an `open` decision older than the
  configured threshold), so nothing became unenforced.

## Links

- `.github/workflows/ci.yml`
- `scripts/check_adr_status.py`
- `adr-cli/src/main/kotlin/com/singularity/todo/adr/cli/AdrCli.kt`
- ADR `2026-11-09-ci-does-not-create-openspec-changes`
- ADR `2026-12-15-the-adr-cli-is-built-by-gradle-and-run-by-just` — its claim
  that CI installs the ADR distribution is superseded in part by this one
