---
title: 'The shard''s verdict is the registry''s verdict'
date: 2026-12-24
status: accepted
tags: ['maestro', 'ci', 'release']
issue: '#721'
---

# The shard's verdict is the registry's verdict

## Context

The promotion from `dev` into `main` merges only when every check is green
(ADR `2026-12-24-a-promotion-merges-only-when-every-check-is-green.md`), and
the E2E lane is part of that: it runs on every pull request into `main`, and
its verdict is the `maestro-results` gate.

The lane's shards are the jobs that run the flows. A shard job failed on the
first flow that failed, whatever the failure was. So a shard was red for a
flow that failed on a cause the repository had already accepted as debt — the
debt the floor (`config/docs/maestro-failure-floor.txt`) and the cause
registry (`config/docs/maestro-debt.yaml`) exist to describe — and the
promotion had to read the lane through its verdict job instead of through its
shards, because a shard's red said nothing about whether the debt was
allowed.

That is a real inconsistency: the promotion's promise is "every job was
green", and the lane's own jobs were red for a state the repository owns.

## Idea

The registry already says what each cause means:

- a cause the registry lists as accepted is debt the repository has agreed to
  carry;
- a cause the registry has never heard of is debt that changed kind, and
  nothing has agreed to carry it;
- a cause the registry marks as `fixed` and that comes back is a regression.

The whole-run gate applies that rule to a suite. A shard can apply the same
rule to its own flows: a shard whose failures are all accepted debt is a
green shard, and a shard whose failure is on a cause the registry does not
accept is a red one.

## Decision

**The shard's verdict is the registry's verdict.**

- The `Run Maestro E2E` step of a shard is soft: it says what happened — the
  step's outcome is still `failure` when a flow failed, so the evidence index
  still reports the shard as failed.
- A new step, `The shard's verdict`, runs `scripts/ci/check-maestro-shard.py`.
  It reads the runner's facts (its exit code and the crashes its logcat
  collector saw), the shard's own reports and the cause registry, and it
  fails the job when a failure is not accepted debt, when the app crashed
  underneath a passing run, or when the shard did not run at all.
- The whole-run gate keeps its own job: it measures the floor for the whole
  suite and prints the debt table. The shard's verdict is per shard; the
  floor is per suite.
- The cause machinery has one owner: `emulator/maestro/_debt.py` holds the
  shape of a failure message, the registry and the verdict a set of causes
  gets, and `emulator/maestro/_reports.py` holds the reader of the JUnit
  reports. The whole-run gate and the shard's verdict read the same code, so
  two judges of the same debt cannot drift apart.

## Rationale

The alternative — a shard that is red for accepted debt — makes the gate's
promise a lie twice over. It is a lie to the reader, who sees a red job and
cannot tell a broken build from a debt the repository owns; and it is a lie to
the promotion, which has to be told about the lane through one job instead of
through the jobs that ran the flows.

The other alternative — dropping the failing flows from the suite — would
make the lane green by testing less, which is the opposite of what a gate is
for.

The rule stays strict where it matters. A cause the registry has never heard
of is red, because nothing has agreed to carry it. A cause that was fixed and
came back is red, because a regression is not debt. A crash under a passing
run is red, because a run that crashed did not test what it says it tested. A
shard that produced no report is red, because no report is not a skip.

And the debt stays visible: the flow still fails, the report still says so,
the whole-run gate still counts it against the floor and still prints the
table of causes with their issues.

## Consequences

- A shard is green exactly when every failure in it is a cause the registry
  accepts. The promotion's "every job green" is now literally true.
- The failure inside the shard is not hidden: the Maestro step's outcome is
  still `failure`, the evidence index still says the shard failed, and the
  flow's own report is still in the artifact.
- The `Post the failure as a warning` step now fires on a genuine finding —
  a new cause or a regression — and not on accepted debt.
- The exception in `docs/architecture/ci.md` — the lane read through
  `maestro-results` while its shards may be red — is no longer needed: the
  shards are green for the same debt the verdict job accepts.
- The cause that made the swipe flow red on the CI host stays open under
  #869 (ADR `2026-12-24-the-ci-e2e-host-swallows-the-swipe-gesture.md`).

## Links

- Issue #721 (the E2E lane)
- Issue #869 (the cause the CI host produces)
- `scripts/ci/check-maestro-shard.py` (the shard's verdict)
- `scripts/ci/check-maestro-results.py` (the whole-run gate)
- `scripts/src/emulator/maestro/_debt.py` (the cause machinery)
- `.github/pkl/workflows/e2e.pkl` (the shard job)
- ADR `2026-12-24-a-promotion-merges-only-when-every-check-is-green.md`
- ADR `2026-12-24-the-ci-e2e-host-swallows-the-swipe-gesture.md`
