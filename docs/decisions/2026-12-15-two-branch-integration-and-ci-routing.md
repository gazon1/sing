---
title: "Two branches, one CI population decision, and no duplicate full run on main"
date: 2026-12-15
status: accepted
tags: [ci, policy, release, testing]
---

## Context

The repository had one trunk (`main`), no branch protection, and a CI workflow
whose population selector knew only "pull request with or without a label",
"push", and "schedule". The workflow could not tell an integration change from
a production release, and its `quick` comparison and baseline ratchet assumed
`origin/main` as the base.

At the time of this change the actual GitHub repository still has `main` as its
default branch, `dev` exists as a branch, and no repository rulesets are active.
The desired model is deliberately small: `dev` is the default integration
branch, `main` is production, and ordinary changes reach `main` through a
`dev -> main` pull request. There are no mandatory `release/*` or `hotfix/*`
branches. Full validation belongs to `dev -> main`; ordinary development gets
the fast population; a nightly or manual run remains available for full
validation.

## Idea

1. Make branch and event state explicit in the one job that selects the test
   population.
2. Keep `config/test-populations.properties` as the only definition of
   population names and tags.
3. Compare change-sensitive gates against the branch the change targets, not
   against a hard-coded production branch.
4. Keep the required check identity stable (`CI gate`) and keep device and
   Maestro workflows explicitly separate until their own policy is implemented.

## Decision

**Target branches (applied in GitHub by #2832).** `dev` is the integration
branch and the intended default branch; `main` is the production/release
branch. The current GitHub default remains `main` until #2832 applies that
repository setting. Normal changes merge into `dev` and reach `main` through a
`dev -> main` PR. An emergency change may enter `main` directly only as a
narrow exception, followed by a mandatory back-merge into `dev`. Squash merge
is the normal merge strategy. One maintainer does not require an independent
approval rule.

**Population selection.** The `changes` job owns one decision:

| event | population |
|---|---|
| PR into `dev` without `run-full-tests` | `fast` |
| PR into `dev` with `run-full-tests` | `full` |
| PR into `main` (`dev -> main` or an emergency head) | `full`, regardless of labels |
| push to `dev` or `main` | `fast` |
| nightly schedule | `full` |
| `workflow_dispatch` | explicit input, default `full`, validated against the properties file |

Unknown or missing labels never promote or downgrade a run by accident. A
label cannot make `dev -> main` fast. Unexpected PR bases or push branches fail
closed instead of producing an empty population. A manual value is
syntax-checked before it is written to `GITHUB_OUTPUT`; the `changes` job then
validates the whole properties file and requires an exact key match through the
shared `workflow_gradle` reader before any downstream Gradle job can run.

**Work per event.** A `dev` PR runs `quick` (the affected-test fast signal)
beside the fast suite. A `dev -> main` PR runs the full suite, slow-test
integrity, coverage floors, static gates, detekt, Android compile/test-compile
with `quick` skipped because it would duplicate a subset. A push to
`dev` runs the fast integration-trunk path. A push to `main` is the minimal
exact-SHA post-merge gate: it runs the fast JVM population without coverage or
slow tests, static gates, Android compile/test-compile and concurrency, and
`CI gate` requires those five leaves to succeed rather than be skipped. It does
not repeat the full suite already run by the `dev -> main` PR. The schedule and
manual dispatch paths keep full validation available. `changes` and
`concurrency` run on every event and must succeed; the other path-filtered jobs
may be skipped only where their event condition allows it.

**One base, scoped to its consumers.** The same expression names
`SGATE_BASE_REF` on exactly two steps: `static` / `detekt baseline ratchet`
and `quick` / `Select the affected tests`. It is deliberately not a
workflow-level variable, because that would leak into the gate tooling's
isolated temporary-repository tests. The expression is the PR target branch on
`pull_request`, the replaced commit on `push`, and the checked-out ref's
remote-tracking ref on schedule/manual runs. `quick` passes that base to
`test-impact-map.py`; the baseline ratchet already reads it. A named base that
cannot be resolved to a merge-base fails closed; the announced `HEAD` fallback
remains only for a local repository where no base was requested.

**Required and separate workflows.** `ci.yml` owns the product verdict behind
the stable `CI gate` check. `android-device-tests.yml` and `e2e.yml` stay
separate and visible in Actions; neither is implied by a green `CI gate`.
Android production and test-source compilation remain in `ci.yml`. The
instrumentation tier's move to a local physical-device policy remains owned
by #2834; this decision does not claim that the hosted workflow was removed.

**GitHub settings (target, owned by #2832).** Rulesets on `dev` and `main` are
applied only after the branch-aware workflow exists on `dev`. They are not
active in the verified current state. The intended policy is: require PRs,
require the exact `CI gate` check from GitHub Actions (app id 15368), require
up-to-date branches, block force-pushes and deletion, and record actual bypass
actors and the emergency procedure. The repository's verified state is recorded
in `docs/architecture/ci.md` and the tracking issue.

## Rationale

- The two branches now answer two different questions: integration readiness
  and production release. Running the same full suite on both sides of a
  `dev -> main` merge buys no new evidence.
- A label is an opt-in for extra validation, not a permission to weaken the
  release path. Making `main` always full removes that ambiguity.
- Keeping `quick` separate preserves fast feedback without turning a subset
  into the required population.
- Naming the comparison base once prevents a PR into `dev` from being measured
  against production `main`.
- Keeping device and Maestro workflows visibly separate is more honest than
  calling them covered by a check that does not run them.

## Consequences

- The `tests` job measures coverage on `dev -> main` PRs even though ordinary
  `dev` PRs still omit it. The old "no measurement on a pull request" rule now
  means "no measurement on the fast pull-request path".
- A push to `dev` still duplicates the fast suite after merge; it is retained
  deliberately as the trunk verification and Allure publication path.
- A push to `main` runs the fast population without coverage and the
  release-critical static/Android/concurrency checks; it can be green while
  device and Maestro workflows remain red because those workflows are separate
  by contract.
- `publish-allure` follows push to `dev` and schedule/manual runs, not push to
  `main`. Full PR evidence remains in artifacts.
- GitHub rulesets are an external setting; the repository cannot make them
  active by itself, and the default branch remains `main` until #2832 changes
  it. Until the rulesets are applied, `CI gate` is advisory in fact.

## Links

- Issues: [#2832](https://github.com/gazon1/sing/issues/2832),
  [#2833](https://github.com/gazon1/sing/issues/2833),
  [#1462](https://github.com/gazon1/sing/issues/1462),
  [#1719](https://github.com/gazon1/sing/issues/1719),
  [#2834](https://github.com/gazon1/sing/issues/2834),
  [#2836](https://github.com/gazon1/sing/issues/2836)
- Prior decisions:
  `2026-10-07-branch-protection-is-unavailable.md`,
  `2026-10-23-a-population-is-a-name.md`,
  `2026-10-23-ci-fast-signal-and-coverage-off-the-pr-path.md`,
  `2026-11-19-the-allure-publication-does-not-block-a-merge-or-a-release.md`
