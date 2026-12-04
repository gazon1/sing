---
title: "CI declares its own checks, and the local loop declares its own"
date: 2026-12-04
status: accepted
tags: ["tooling", "gates", "ci"]
---

# CI declares its own checks, and the local loop declares its own

## Context

The static gates of this repository had five layers for one task:

- `scripts/src/sgate/commands/_registry.py` held a `GateSpec` per gate: name,
  mode, command;
- `scripts/src/sgate/gate_manifest.py` held a second table: where each gate runs
  (a shell line, a cluster, somewhere else) and the prose above that line;
- `scripts/ci/static-gates.sh` was a 900-line generated shell registry — a
  rendering of the two tables above, not a source of behaviour;
- `sgate run-all` discovered the gates, dispatched them, aggregated their
  verdicts and printed them;
- the generated catalogue (`docs/scripts/gate-registry.md`) and the cost report
  that read it were checked by gates of their own, so the framework was
  maintained by the framework.

Every layer existed to keep the others in step, and each layer was a place a
gate could be forgotten. The cost was paid twice: once in the code that had to
stay in step, and once in the reviews that had to notice when it did not.

The inventory work of #3350 had already answered the question the framework was
built to answer: which checks are retained, and who owns each of them. Fifty
checks need no JVM and no build output; they are scripts in `scripts/`, and
each of them runs in about a second.

## Idea

- The CI workflow is the CI declaration: one readable step per retained check.
- `hk.pkl` is the local declaration: one step per check, and the local loop
  keeps its lanes.
- The framework that existed to keep two declarations in step is deleted, not
  replaced by another one.

## Decision

**CI owns its orchestration.** The `static` job of `.github/workflows/ci.yml`
carries fifty steps — one per retained check, each naming the script it runs.
No step calls a runner, a registry or a generated file. The job's name and the
required check name (`CI gate`) are unchanged.

**The local loop owns the local selection.** `hk.pkl` carries the same fifty
checks as `exclusive = true` steps named `gate: <name>`, with no profile, so
they run in every lane — `full`, `affected` and `fast`. `check.sh` stays
what it was: a thin wrapper that maps a flag to a profile and runs
`hk check --all`.

**There is no registry and nothing is generated.** Deleted: `_registry.py`,
`gate_manifest.py`, `gates.py`, `gate_reachability.py`, the `run-all` and
`render-*` commands, `scripts/ci/static-gates.sh`,
`scripts/ci/new-gate.py`, the generated catalogue, the eight hand-written
per-gate adapters that only existed for the runner, and the modules that were
runner-only.

**The `sgate` package keeps the utilities that have callers.**
`whereami`, `gate-costs`, `host-load`, `checkout-state` and
`device-holders` survive, along with the `gatekit` they are built from; the
runner-only modules (`models.py`, `commands/_runner.py`) are gone.

**Two gates that were shell functions became scripts.**
`scripts/ci/check-actionlint.sh` and `scripts/ci/check-yaml-syntax.sh` are
what CI and `hk.pkl` call, so the check has one owner and one command.

**The kover minimum moved into the checker that judges it.**
`scripts/check-coverage-floor-declaration.py` holds `KOVER_MIN_FLOOR = 60`
itself. It used to read the number back out of the registry that the registry
had deleted; a gate that reads the minimum from the file it judges sees only
what that file says, and lowering both together would look like a policy
change rather than one.

**The affected lane names a lane, not a script.**
`scripts/changed-modules.py` used to plan `bash scripts/ci/static-gates.sh`
for a change under `scripts/`, `docs/` or `config/`. It now plans
`hk check --all --profile fast` — the lane that runs those checks. The plan
still answers "what does this change break", and the answer is still a lane
that exists.

## Scope correction: the release check is not a static gate

Review of #3361 found that one of the fifty is not one of them.
`scripts/check-release-tags.py` judges release bookkeeping: the committed
snapshot of past releases (`config/docs/releases-snapshot.json`) and whether
the releases recorded in it describe themselves — their assets, their manifest,
their checksums. An application pull request has no release to describe, so
making it wait for release bookkeeping is a dependency with no purpose.

- **The check leaves the unconditional lane.** In `ci.yml` it runs only when
  the snapshot itself changed: a new path filter `release` on
  `config/docs/releases-snapshot.json`, published as
  `changes.outputs.release`.
- **The release being published is checked where it is published.** The
  `publish` job of `release.yml` stages the files the release is made of,
  writes the manifest and the checksums beside them, and then asks the same
  rules about those files:
  `python3 scripts/check-release-tags.py --dist dist --tag "$GITHUB_REF_NAME"`.
  The rules are the same code (`_findings_for_release`), so a release is
  judged by the rules that judge recorded releases.
- **The local lane keeps the snapshot check unconditionally.** It reads one
  committed file and costs less than a second.

The `--dist` mode reads the staged directory rather than asking GitHub. A
release that is being published does not exist on GitHub yet — it is a draft at
best, and a draft's assets are not visible to a fresh API call — so the files
that will be attached are the only description of it that is complete at the
moment the check runs.

## Performance: the sequential implementation, measured

The reviewer asked for numbers instead of an assumption. The runner that was
deleted dispatched the fifty checks through a thread pool with concurrency 8;
the replacement runs them one after another, in CI and in `hk`. What that
costs was measured on the base commit (`746e1fc5f5`) and on this branch
(`652e767416`), on the same machine, and from the two CI runs of the same
workflow.

**In CI the difference is inside the noise.** The `static` job took 98 s before
(run `47312047775`) and 107 s after (run `47358480950`) — nine seconds more on
a job whose own run-to-run spread is much wider: across forty sampled runs of
the same job on `main` the total ranged from 46 s to 492 s, and the checkout
step alone from 34 s to 74 s. A third run of this branch, on the final
docs-only commit (run `47360646213`), took 130 s — the same spread, from a
change that touched no gate. The nine seconds are not the gates. The fifty gate
steps together took about 27 s after the refactor, while the single
`sgate run-all` step they replaced took 14 s and printed a per-gate table
summing 98 480 ms — the runner was measuring the checks twice, once inside the
pool and once in the table it printed, and the table's numbers were not the
job's cost. The setup steps dominate the job either way: 79 s before, 76 s
after (checkout, `mise`, the gate composite action, Node, Deno).

**Cold versus warm caches.** In the forty sampled runs `mise` took 11–16 s
every time, including the runs that took the longest; the toolchain is
cache-backed and was warm in all of them, so a genuinely cold run was not
observed and is not claimed here. The gate tooling step (8 s before, 7 s
after) and the checkout step (53 s → 50 s) are warm in the same way. What the
samples do establish is that the sequential implementation is not paying for a
cold cache on every pull request.

**Locally the sequential loop is slower than the pool, and the gap is real.**
`./sg run-all` on the base commit: 17.0 s wall (73.3 s user, 7.3 s sys) with
the pool running eight checks at a time. The same fifty checks on this branch
as `hk check --all --profile fast`: 97.1 s wall (60.8 s user, 13.4 s sys), one
after another. The user time barely moved — 73 s against 61 s — which is the
signature of a workload that was always CPU-bound and is now serialised. The
two numbers are not a clean A/B (the `hk` lane also pays hk's own startup, and
the base worktree's `preflight-gate-tools.sh` fails there because the
machine's installed `sgate` belongs to another checkout, so the preflight is
excluded from both sides), but the direction is not in doubt.

**Conclusion: CI is not paying for the regression, the local loop is.** The CI
job's cost is dominated by setup, and the gates are a small part of it. The
local lane, where the fifty checks *are* the work, is where serialisation
shows: roughly a minute and a half instead of roughly a quarter of a minute.

**What is deliberately not done.** The reviewer allowed for native GitHub
Actions parallelism if the regression were material. In CI it is not: +9 s on
a job that varies by hundreds of seconds, and the gates are ~27 s of it.
Parallelising the `static` job would mean either matrixing fifty
invocations, each paying its own checkout and setup (76 s of the job), or
adding a dispatcher — which the issue forbids and the reviewer repeats. The
sequential implementation therefore stays, and the local cost is accepted as
the price of having one declaration instead of a runner.

## Rationale

**A generated mirror of a declaration is a second thing to keep true.** The
shell registry existed so that CI and the local loop could share one list. The
cost was a generator, a checker for the generator, a catalogue and a doc that
had to agree with all of them — for a list of scripts that each run in about a
second and each say what they do in their own output.

**A step that names its script is a step a reader can judge.** Fifty explicit
steps in a workflow are longer than one call to a runner, and they are
readable: a reader of the CI log sees which check failed, in the CI log, where
they were looking. The runner summarised it and printed a table.

**The issue's own boundary.** The issue says the workflow is the sole CI
declaration and that no second manifest is to be introduced; a checker that
compared the workflow with `hk.pkl` would be exactly the second manifest the
issue refuses, one level up.

## Consequences

- **A gate is declared twice, by hand.** A gate that lives in the workflow and
  not in `hk.pkl` — or the other way round — is a defect the review catches,
  not one a gate catches. Nothing in the tree enforces the parity that
  `check-gate-wiring.py` used to enforce. This is the real price of the
  change, and it is a review price, not a code price.
- CI is one step per check, so the `static` job's log is fifty steps long
  instead of one. The job runs the same fifty checks in the same order, in
  about a minute (measured: the job takes 98 s before the refactor and 107 s
  after, and the fifty steps are ~27 s of it).
- The local loop runs the same fifty checks; `hk` runs them one after another
  (`exclusive = true`), so the loop does not start fifty interpreters at once.
  The price is wall time: ~97 s for the fifty checks against ~17 s for the
  deleted pool (see the performance section).
- `scripts/changed-modules.py`, the pre-push hook's declaration
  (`gatekit/pre_push.py`) and `config/hooks/pre-push.json` no longer point at
  a registry that does not exist.
- The published cost page lost the "gates" section of its baseline: a gate is
  a step of the loop now, and a step that is timed twice is a step that costs
  twice.
- The release bookkeeping check is no longer part of the unconditional
  pull-request lane: in CI it runs when the release snapshot changes, and the
  release being published is checked in the release workflow itself.
- The historical specs that named the registry (`specs/001`, `specs/013`,
  `specs/016`) are records of the design of their moment; they are in the
  dead-reference baseline rather than rewritten.

## Links

- `.github/workflows/ci.yml`, `hk.pkl`, `check.sh`
- `scripts/ci/check-actionlint.sh`, `scripts/ci/check-yaml-syntax.sh`
- `scripts/changed-modules.py`, `scripts/check-coverage-floor-declaration.py`
- `scripts/src/sgate/` (`whereami`, `gate-costs`, `host-load`,
  `checkout-state`, `device-holders`, `gatekit/`)
- `docs/architecture/ci.md`, `docs/architecture/registering-a-gate.md`,
  `docs/tools/README.md`, `docs/testing/gate-costs.md`
- gazon1/sing#3351, #3354, #3350, #3349
