---
title: 'The promotion refuses every red job'
date: 2026-12-24
status: accepted
supersedes: 2026-12-24-a-promotion-merges-only-when-every-check-is-green
tags: ['release', 'ci', 'tooling']
issue: '#721'
---

# The promotion refuses every red job

## Context

ADR `2026-12-24-a-promotion-merges-only-when-every-check-is-green.md` made the
promotion refuse a red check run of the head commit. It kept one exception:
the shards of the E2E lane were read through the lane's verdict
(`maestro-results`), so a red shard did not refuse the promotion as long as
that verdict was required and green.

The exception was there for a good reason — a shard used to be red for a flow
that failed inside the accepted debt floor, and the verdict was the job that
could tell debt from a regression. But the promotion was merged with a red
shard anyway: the promise "every job of the run is green" was not true, and
the reader of the merge saw a red job and could not tell whether the build was
broken or the repository was carrying debt.

ADR `2026-12-24-the-shards-verdict-is-the-registrys-verdict.md` removed the
reason for the exception: a shard now judges itself with the cause registry,
so a shard whose failures are all accepted debt is green, and a shard whose
failure is on a cause nobody accepted is red.

## Idea

The exception existed to let the promotion interpret a job it could not read.
Now that no job needs interpreting, the promotion reads jobs and nothing else.

## Decision

**The promotion refuses every red job of the head commit. There is no
exception for a lane.**

1. `scripts/release/promote.py` requires every context of the branch
   protection to be reported and successful, and then requires every other
   check run of the head commit to be green as well.
2. The E2E shards are read as jobs, like every other job. A shard that is red
   refuses the promotion — not because the flow behind it failed, but because
   the shard's own verdict says that the failure is not debt the repository
   owns.
3. A skipped job is still green (the event made it inapplicable), and a job
   that is still running is still not green.

## Rationale

An exception in a gate is a place where the gate's promise is not kept, and a
promise that is kept "except when the lane says so" is a promise the reader
cannot check for themselves: they see a red job and have to know the rules to
know whether it matters.

The registry already makes the distinction the exception used to make. A
cause the registry accepts is debt; a cause it has never heard of, and a
cause it marks as fixed that came back, are not. The shard reads the same
registry as the lane's verdict, so the shard is green exactly when the debt
is allowed, and the promotion has nothing left to interpret.

The failure does not disappear: the Maestro step still fails, the flow's
report still says the flow failed, and the lane's verdict still counts it
against the floor. What disappears is the mismatch between "the promotion
merged a red run" and "the promotion merges only green runs".

## Consequences

- The promotion's rule is one sentence long: every job of the run is green, or
  the promotion is refused.
- A shard that carries a cause the registry does not accept refuses the
  promotion by itself; the lane's verdict is no longer the place where that
  is noticed.
- The debt stays visible in the artifacts of the run, and a shard that is
  green because of accepted debt says why in its own log.

## Links

- Issue #721 (the E2E lane)
- ADR `2026-12-24-a-promotion-merges-only-when-every-check-is-green.md`
- ADR `2026-12-24-the-shards-verdict-is-the-registrys-verdict.md`
- ADR `2026-12-17-the-ci-gate-is-the-only-verdict.md`
- `scripts/release/promote.py`, `scripts/ci/check-maestro-shard.py`
- `docs/architecture/ci.md`
