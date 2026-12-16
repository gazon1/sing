---
title: "A dev PR runs the fast signal, and full validation moves to dev -> main"
date: 2026-12-16
status: accepted
tags: [ci, policy, testing, performance]
issue: "#2833"
---

# A dev PR runs the fast signal, and full validation moves to dev -> main

## Context

The two-branch model in
`2026-12-15-two-branch-integration-and-ci-routing` made `dev` the integration
branch and `main` the release branch, and selected `fast` on `dev` PRs. The
workflow still carried an `all: '**'` path filter and checked
`needs.changes.outputs.all == 'true'` in `static`, `detekt`, `tests` and
`android`. A catch-all filter matches every changed file, so the target filters
stopped selecting work: a PR touching only CI, scripts and docs ran detekt, the
full JVM suite, Android and concurrency.

PR #3635, whose 21 files were mostly CI, scripts and docs, measured the cost:
detekt 28m35s, JVM tests 9m27s, static gates 7m24s, affected tests 6m47s,
Android 4-5m and concurrency 4m24s. The merge waited for detekt. The push to
`dev` repeated the same loop with coverage (14m38s of JVM tests), detekt
(27m05s) and Allure (15m27s).

The branch model was right; the work per event was still copied from the
single-trunk policy. A `dev` PR is an integration signal. The full verdict
belongs to the promotion to `main`, the scheduled runs and an explicit manual
run.

## Idea

1. Let the existing path filters decide again: remove `all: '**'` and every
   `needs.changes.outputs.all` branch.
2. Run on a `dev` PR only the fast signal: `quick` affected tests, path-filtered
   `static` gates for tooling/docs changes, and a path-filtered compile-only
   Android free leg when Android, shared or Desktop code changed.
3. Move detekt, the full JVM suite with slow tests and coverage, the full
   Android matrix and concurrency to `dev -> main`, the schedule and manual
   dispatch.
4. Make push to `dev` a short integration check without detekt, coverage or
   Allure; keep push to `main` as the minimal exact-SHA gate.
5. Accept and record the trade: a `dev` PR can merge a defect that only the
   full JVM or detekt lane catches. It is caught by `dev -> main`, the nightly
   run, or push.

## Decision

**Remove the catch-all filter.** `changes` no longer declares an `all` output
or an `all: '**'` filter, and no job tests `needs.changes.outputs.all`. The
target filters (`android`, `shared`) now select the Android compile leg on a
`dev` PR; `scripts` and `gates` select `static`.

**Work per event.**

| event | population | jobs |
|---|---|---|
| PR into `dev` | `fast` | `quick`; path-filtered `static` for `scripts`/`gates`; path-filtered Android free compile-only leg for Android/shared changes; `changes`; `ci-gate`. No `tests`, `detekt`, `concurrency`, coverage or Allure |
| PR `dev -> main` | `full` | `static`, `tests` with slow tests and coverage floors, `detekt`, full `android`, `concurrency`, `changes`, `ci-gate`; `quick` and `publish-allure` skipped |
| push to `dev` | `fast` | `static`, fast `tests` without coverage or slow tests, full `android`, `concurrency`, `changes`, `ci-gate`; `detekt`, `quick` and `publish-allure` skipped |
| push to `main` | `fast` | minimal exact-SHA post-merge gate: `static`, fast `tests` without coverage/slow, `android`, `concurrency`, `changes`, `ci-gate`; `detekt`, `quick` and `publish-allure` skipped |
| nightly schedule | `full` | the full set with slow tests, coverage and `publish-allure` |
| weekly schedule | `full` | the full set with Gradle and Robolectric caches disabled (cold run) |
| `workflow_dispatch` | requested, default `full` | the full set with `publish-allure`; `cold_cache=true` disables the Gradle and Robolectric caches |

**The old label is gone.** `run-full-tests` no longer changes the population or
runs heavy jobs on a `dev` PR. Full validation is selected by the event and the
branch pair, and the manual dispatch is the explicit full-run escape hatch. A
manual population name and its syntax are still validated against
`config/test-populations.properties`.

**`CI gate` judges the event.** On a `dev` PR it requires `changes` and `quick`
and allows the heavy leaves to be skipped only where the event/path condition
allows it. On `dev -> main`, schedule and manual runs it requires `static`,
`tests`, `detekt`, `android` and `concurrency` to succeed. On push to `dev` it
requires `static`, `tests`, `android`, `concurrency` and `changes`; on push to
`main` it requires those same release-critical leaves for the exact SHA.
Allure remains advisory.

**The compromise is the contract.** `dev` is the fast integration contour;
`main` and scheduled/manual full runs carry the complete verdict. A PR into
`dev` is not claimed to have run detekt or the full JVM suite. When a defect is
found only there, that is the expected cost of keeping development merges fast,
and the fix closes the gap on the promotion or nightly path.

## Rationale

`all: '**'` made every path filter true and silently returned the workflow to
the single-trunk workload. Removing it is not a weakening by itself: it lets
the filters express the paths a lane actually reads.

The heavy lanes are valuable, but their value is release and scheduled
evidence, not a tax on every development merge. Detekt alone was 28 minutes on
a documentation-heavy PR, and the Kover agent adds minutes to every JVM run it
touches. The `dev -> main` PR, the nightly run and manual dispatch still run
all of them, so the code that reaches production is still fully judged.

Keeping one population selector in `changes` preserves the existing
population contract. The branch-aware selector chose `fast` on `dev`; the
missing piece was the job policy that consumed it.

## Consequences

- A `dev` PR is bounded by the affected-test signal, path-filtered static
  gates and the compile-only Android leg instead of waiting for detekt or the
  full suite.
- A defect that only the full JVM suite or detekt catches may merge into `dev`.
  It is caught before production by the `dev -> main` PR or the nightly run;
  this is accepted and documented rather than rediscovered as a bug.
- `push` to `dev` no longer measures coverage or publishes Allure. Coverage is
  measured on `dev -> main`, the schedule and manual dispatch; Allure publishes
  on the schedule and manual dispatch.
- The weekly cold run pays one full run without caches and proves a fresh
  Gradle/Robolectric home can resolve the build. It is the only scheduled run
  that disables the caches; the nightly run keeps the warm path.
- `run-full-tests` is retired from `ci.yml`; the branch/event table and
  `cold_cache` are the selectors.
- The recorded CI cost page will stay stale until the next run with the new job
  conditions is recorded; it is a record of an earlier loop, not a contract.

## Links

- `.github/workflows/ci.yml`
- `.github/actions/setup-jvm-gradle/action.yml`
- `scripts/tests/test_ci_branch_policy.py`
- `scripts/tests/test_allure_publication_workflow.py`
- `docs/architecture/ci.md`
- `docs/decisions/2026-12-15-two-branch-integration-and-ci-routing.md` — the
  branch and population decision this one refines
- `docs/decisions/2026-10-23-ci-fast-signal-and-coverage-off-the-pr-path.md`
- `docs/decisions/2026-11-09-the-affected-tests-job-runs-when-the-run-is-not-the-whole-population.md`
