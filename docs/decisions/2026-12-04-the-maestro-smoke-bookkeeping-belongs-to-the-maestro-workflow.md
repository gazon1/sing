---
title: "The Maestro smoke bookkeeping belongs to the Maestro workflow"
status: accepted
date: 2026-12-04
tags: ["ci", "maestro", "gates"]
issue: "#3368"
---

# The Maestro smoke bookkeeping belongs to the Maestro workflow

## Context

`scripts/check-maestro-smoke-suite.py` checks two bookkeeping contracts:

- the number written in `Maestro/CONVENTIONS.md` against the number of flows
  that carry the `smoke` tag;
- the largest smoke shard against the largest full-suite shard.

Both are about the Maestro suite, its documentation and the shard plan. They
say nothing about the application, and they used to run unconditionally in the
generic static lane — a pull request that changed a Compose screen paid for
a check about Maestro flows.

The repository already has a workflow that owns those inputs: `e2e.yml` runs
the Maestro suite, and its `plan` job reads the shard plan
(`config/docs/e2e-shards.txt`) through the repository's only shard-plan
parser, `scripts/e2e-shard-plan.py`.

## Idea

A check about a corpus belongs to the workflow that owns that corpus. It runs
when the corpus changes, and on the run that exercises the corpus anyway.

## Decision

- Add a `maestro` output to the `changes` job, computed by the existing
  `dorny/paths-filter` step, covering the inputs the check reads:
  `Maestro/**`, `config/docs/e2e-shards.txt`,
  `config/docs/maestro-flow-timings.txt`, `scripts/e2e-shard-plan.py`,
  `scripts/maestro-flow-timings.py`, `scripts/check-maestro-smoke-suite.py`,
  and the three project-local packages the check imports:
  `scripts/src/emulator/**`, `scripts/src/scanners/**` and
  `scripts/src/sgate/**`. The check reads the flows through the runner's own
  reader, and the runner's reader is an input: a change to it changes what
  the check sees.
- The `maestro smoke suite matches the doc` step in the static lane runs when
  that filter fired, or on a manual run of the workflow. An app-only pull
  request no longer runs it, and the trunk gets one verdict instead of two:
  the Maestro workflow already checks the same relationship there.
- Add a `smoke-suite` job to `.github/workflows/e2e.yml`, next to the Maestro
  jobs it belongs with. It runs the same command on the paths that already
  run Maestro — the nightly cron, a manual run, a push to the trunk, a
  labelled pull request — so the smoke/full shard relationship is checked
  even when nothing changed.
- The check keeps both of its assertions, and keeps reading the shard plan
  through `scripts/e2e-shard-plan.py`. No second parser, no second workflow,
  no new runner.
- The local step in `hk.pkl` stays: `hk` cannot scope a step by path, and the
  local loop is the surface where a check runs before it is pushed.

## Rationale

- The two assertions are worth keeping: the number in the conventions is a
  promise about the suite a pull request runs, and the shard comparison is
  what keeps that promise affordable.
- Running them in the Maestro workflow costs nothing extra on the path that
  already runs Maestro, and it puts the check next to the flows it reads.
- The `dorny/paths-filter` step is already the repository's one answer to
  "did this corpus change". A second registry of Maestro paths would be a
  list to keep in step with the flows.
- The shard plan has exactly one parser, and it stays the one: a check that
  parsed `config/docs/e2e-shards.txt` a second way would be a second place
  for the plan to be wrong.

## Consequences

- An application-only pull request does not run the smoke bookkeeping.
- A change to a Maestro flow, its tags, the shard plan, the recorded timings,
  the conventions or any module the check imports still runs the check, and
  so does the nightly and the manual Maestro run.
- `scripts/tests/test_maestro_smoke_scope.py` computes the check's own
  project-local dependency closure and fails when the `maestro` filter does
  not name it, so the filter follows the check instead of guessing at it.
- The static lane lost an unconditional step; the Maestro workflow gained a
  job of five minutes.
- The inventory row for this check
  (`docs/decisions/2026-12-03-the-static-gate-inventory-keeps-only-concrete-invariants.md`,
  #87) becomes **MOVE**, and the inventory's counts follow.

## Links

- Issue #3368 (parent #3354)
- `docs/decisions/2026-12-03-the-static-gate-inventory-keeps-only-concrete-invariants.md`
- `.github/workflows/e2e.yml`
- `scripts/check-maestro-smoke-suite.py`
- `scripts/e2e-shard-plan.py`
- `scripts/tests/test_maestro_smoke_scope.py`
- `Maestro/CONVENTIONS.md`
