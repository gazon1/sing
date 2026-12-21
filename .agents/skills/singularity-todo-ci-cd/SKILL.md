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

`ci.yml` carries the jobs that produce verdicts, and each one answers a
different question:

| job | what it answers | when it runs |
|---|---|---|
| `static` | do the gates pass, and can they still fail? | path-filtered to tooling changes on a `dev` PR; unconditional on push, `dev -> main`, schedule and manual dispatch |
| `detekt` | is the code clean? | `dev -> main`, schedule and manual dispatch only; skipped on `dev` PRs, push `dev` and push `main` |
| `quick` | do the tests THIS change can break pass? | a `dev` pull request only, running the fast population; this is the only JVM test lane on that path |
| `tests` | is the suite green, and (where asked) is the coverage floor met? | `dev -> main` (full with slow tests and coverage), push `dev`/`main` (fast without coverage), schedule and manual dispatch |
| `concurrency` | do the release-critical write classes still prove atomicity? | `dev -> main`, push `dev`/`main`, schedule and manual dispatch; skipped on `dev` PRs |
| `android` | does the Android target compile? | path-filtered compile-only free leg on a `dev` PR for Android/shared changes; full free/pro matrix on `dev -> main`, push `dev`/`main`, schedule and manual dispatch |

Four facts about them are not obvious from the file:

- **Fast pull requests run no coverage measurement; full ones do.** The Kover
  agent is attached by `enableCoverage()` in `settings.gradle.kts`, and the
  fast path passes `-Pcoverage.enabled=false`; the `tests` job's coverage steps
  are gated on `COVERAGE_ENABLED`, which is on only for a `dev -> main` PR, the
  schedule and manual dispatch. The agent is a property of the CONFIGURATION, so
  dropping a coverage task from an invocation does not drop the cost. Push
  `dev` runs the fast population without coverage; `push main` runs the fast
  population without coverage as the release-critical exact-SHA post-merge
  gate, and `CI gate` on that path requires static, tests, concurrency, Android
  and changes to succeed rather than be skipped.
- **`quick` is the whole JVM test lane on a dev PR.** A dev PR deliberately
  skips the full JVM suite, detekt, concurrency and Allure; a defect those
  lanes uniquely catch is caught on `dev -> main`, the schedule, or push. The
  `all: '**'` catch-all filter and `needs.changes.outputs.all` checks are gone,
  so the path filters select `static` and the Android compile leg for real.
- **The gate suite's own tests are conditional.** They run whenever `static`
  runs — on a change to the tooling corpus (`scripts/**`, `config/**`,
  `.github/**`, `.githooks/**`) or on the trunk/full paths. A change to the app
  cannot make a gate stop working.

The fast-signal decision is ADR
`2026-10-23-ci-fast-signal-and-coverage-off-the-pr-path`; the two-branch
routing is ADR `2026-12-15-two-branch-integration-and-ci-routing`, refined by
`2026-12-16-dev-prs-run-the-fast-signal-only`.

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
