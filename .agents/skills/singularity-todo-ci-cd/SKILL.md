---
name: singularity-todo-ci-cd
description: How the gate suite, the CI workflows and the review verdicts fit together in the Singularity Todo repository. Use when adding or changing a gate, when waiting for CI to finish, when the gate tooling is suspected of measuring another checkout, or before opening a pull request. Covers the two surfaces that declare the gates (the CI workflow and hk.pkl), the measurement gates and their floors, and where a review verdict is recorded.
---

# CI, the gates and the review verdicts

## The gates live in two surfaces, both by hand

There is no gate registry and nothing is generated. Every gate is written out
twice:

- **CI** — the `static` job in `.github/workflows/ci.yml` carries one step per
  gate, and that job is the CI orchestration;
- **local** — `hk.pkl` carries one `exclusive = true` step per gate, named
  `gate: <name>`, so a gate that is in CI is also in the local selection.

A new gate is one step in `ci.yml` plus one step in `hk.pkl`; a gate that
lives on one surface and is missing from the other is a defect. `check.sh` is a
thin wrapper over `hk`. The intended single required check is `CI gate` from
GitHub Actions; while no ruleset is active it does not block a merge.
The composition of the workflows and the recipes are in the skill
`singularity-todo-quality-tools`.

## Waiting for CI — one command, not a poll loop

```bash
gh pr checks <pr> --watch --interval 60   # waits to the end, prints the verdict
```

Ten `sleep 30 && gh pr checks` is ten rounds of context spent on nothing, and
it is exactly what the "a long run is one background task" rule forbids.
`--watch` waits by itself and hands over the final verdict in one line.

## The gate tooling is installed, not put on `PYTHONPATH`

On a machine with several clones, invoking a bare `sgate` can resolve outside
the checkout. Use the project command instead:

```bash
just setup
just sgate whereami
```

`just sgate` is a direct `uv run --project scripts/src --group docs sgate`
recipe. A manual `PYTHONPATH` inside a script is not a setup: the gate unit
tests run with a minimal environment.

## The job graph — where each verdict is produced

`ci.yml` carries four jobs that produce verdicts, and each one answers a
different question:

| job | what it answers | when it runs |
|---|---|---|
| `static` | do the gates pass, and can they still fail? | a change to the gates, or on `dev` / a `main` push |
| `detekt` | is the code clean? | pull requests, `dev` pushes, schedule, manual dispatch; skipped on `push main` to keep the exact-SHA post-merge gate minimal |
| `quick` | do the tests THIS change can break pass? | a `dev` pull request running the fast population |
| `tests` | is the suite green, and (where asked) is the coverage floor met? | wherever app code changed; fast on `dev` PRs, `dev` pushes and `push main` (the minimal exact-SHA post-merge release gate), full on `dev -> main`, the schedule, manual dispatch or a PR labelled `run-full-tests` |

Three facts about them are not obvious from the file:

- **Fast pull requests run no coverage measurement; full ones do.** The Kover
  agent is attached by `enableCoverage()` in `settings.gradle.kts`, and the
  fast path passes `-Pcoverage.enabled=false`; the `tests` job's coverage steps
  are gated on `COVERAGE_ENABLED`, which is on for a `dev -> main` PR, a push
  to `dev`, the schedule, a manual run, or a PR labelled `run-full-tests`. The
  agent is a property of the CONFIGURATION, so dropping a coverage task from
  an invocation does not drop the cost. `push main` runs the fast population
  without coverage as the release-critical exact-SHA post-merge gate; `CI gate`
  on that path requires static, tests, concurrency, Android and changes to
  succeed rather than be skipped.
- **The gate suite's own tests are conditional.** They run when the gate
  corpus changed (`scripts/**`, `config/**`, `.github/**`) or on the schedule —
  the `changes` job computes that and the `meta` job reads the answer. A
  change to the app cannot make a gate stop working.

The fast-signal decision is ADR
`2026-10-23-ci-fast-signal-and-coverage-off-the-pr-path`; the two-branch
routing is ADR `2026-12-15-two-branch-integration-and-ci-routing`.

## The gates are measurements, not booleans

All of them are blocking. The spec is
`openspec/specs/test-execution-integrity/spec.md`, the decision is ADR
`2026-10-04-measurement-integrity`:

- `check-test-runs.py --require <set>` — ran fewer classes/tests than the
  floor, **or** skipped any;
- `:koverVerify` — the INSTRUCTION/BRANCH/LINE coverage of
  `com.singularity.todo.*` is below the floor 27/20/27;
- `check-flaky-tests.py --current DIR --previous DIR`;
- `unittest discover -s scripts/tests` — a regression in the gates themselves
  (~3 min on 1750 tests).

The floor is the **smallest** legitimate run: a failure is to be
investigated, not regenerated.

## Before a PR — a review by a separate agent

The `code-review-pr-workflow` skill: it gets the diff, not the code, and it
has no pressure of implementation context — so it catches what the gate does
not (the state contract, an alias, an entry in the issues registry). The gate
catches the mechanics; the review catches the meaning.

## autofix.ci (PR auto-fix)

`.github/workflows/autofix.yml` (workflow **name must be `autofix.ci`**) runs detekt
`--auto-correct` per module on pull requests (plus `workflow_dispatch`) and hands the
diff to `autofix-ci/action@c5b2d67aa2274e7b5a18224e8171550871fc7e4a`, which pushes a
fix commit via the autofix.ci GitHub App. The App must be installed on the repo or
nothing is pushed. It is not part of the `CI gate` job graph — it is a convenience,
not a verdict.

The correction runs via `python3 scripts/lint-autofix.py`, which discovers modules from
`changed-modules.py --detekt-tasks`, runs detekt `--auto-correct` once per module, and
reports the changed files. Do not inline a task list and do not collapse it into one
invocation — `--auto-correct` only reaches the last detekt task of an invocation.

On a pull request it corrects only the modules whose files changed (all modules when
build/config/settings change; exits 0 when no module files changed), so a typical PR
is fast. `BASE_REF` (`github.base_ref`) and `fetch-depth: 0` are required for the base
comparison; without them it falls back to correcting every module.

The layout is corrected by ktlint, which is a separate CLI now: `python3
scripts/ktlint-lint.py --format`. Do not add a push-to-main trigger: it would
commit to the trunk and risk a run loop.

## The review verdict is a file, not a recollection

Every change that is not in the baseline has `.specify/reviews/<slug>.md`:
the change, the verdict (`pass`/`fail`), the date, the PR, and what the
review found. The file name is the **slug without the date prefix**: for the
directory `2026-10-22-the-read-surface` the verdict lives in a file named
`the-read-surface`.

The gate `review verdicts cover every change` requires it. The changes that
predate the rule are in `config/docs/review-verdicts-baseline.txt`, and that
list only shrinks: `--update-baseline` prunes it but never adds to it, and
adding an entry is a manual edit that shows up in the diff. A scaffold that
spec-kit has just created is exempt from the rule until somebody writes the
verdict.
