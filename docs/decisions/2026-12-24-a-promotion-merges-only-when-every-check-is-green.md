---
title: 'A promotion merges only when every check of the head commit is green'
date: 2026-12-24
status: superseded
superseded-by: 2026-12-24-the-promotion-refuses-every-red-job
tags: ['release', 'ci', 'tooling']
issue: '#721'
---

# A promotion merges only when every check of the head commit is green

## Context

`dev` was merged into `main` while the run of the merged commit was red.

The merge itself was legal: `main` demands three contexts (`CI gate`,
`easement`, `Migrations`), and all three were green. The red job was in the
E2E lane — a Maestro shard, and with it the `maestro-results` verdict that
measures the lane. Two things had to be true for that red run to be
invisible to the merge, and both were:

1. **The lane was advisory.** Issue #721 made the E2E lane advisory on
   purpose: a failing Maestro flow was a warning, not a gate. The lane's own
   verdict was not in the branch protection, so nothing about it could block
   anything.
2. **The lane did not even run on the promotion pull request.** The workflow
   triggered for pull requests into `main`, but its `plan` job was gated on
   the `run-maestro` label. The promotion pull request carried no label, so
   the plan job was skipped, the shards were skipped, and the verdict was
   skipped. The lane produced no context at all — not a green one and not a
   red one. A required context that is never reported is a context that is
   never satisfied, so the lane could not have been made required without
   first making it run.

The result was a promotion that carried a red lane into `main`, and a
release cut from a commit whose own test lane had failed.

## Idea

Every lane that judges the promotion has to produce a verdict, that verdict
has to be required, and the promotion has to refuse when any check of the
head commit is red.

## Decision

**The E2E lane runs on every pull request into `main` and reports its verdict
as a required context, and the promotion refuses to merge when any check of
the head commit is not green.**

1. The `run-maestro` label is gone. The `plan` job of `e2e.yml` runs for
   every pull request event, and the trigger types are `opened`, `reopened`
   and `synchronize` — so the lane has a verdict for the pull request as it
   is, not only after somebody asks for it. A pull request into `dev` does
   not run this workflow at all: the trigger filters on `branches: [main]`.
2. `maestro-results` is a required status context on `main`, next to `CI
   gate`, `easement` and `Migrations` — and next to `osv` and `instrumented`,
   which the protection already demanded and which had no verdict of their
   own to spare. It is the lane's verdict: the job that measures the debt
   floor and the cause registry, not a shard.
3. `scripts/release/promote.py` reads the branch protection and requires
   every context of it to be reported and successful. It then requires every
   *other* check run of the head commit to be green as well. A lane that has
   a verdict in the branch protection is read through that verdict; a lane
   that has none is read through its jobs, and all of them have to be green.
4. The one exception is the shards of the E2E lane, and it is an exception
   only while the verdict is required and green: a shard is red whenever a
   flow failed, and a flow that failed inside the accepted debt floor
   (`config/docs/maestro-failure-floor.txt`) is a state the repository owns,
   not a broken build. The verdict is what says the difference — a cause the
   registry marks as fixed that comes back is a regression, and the verdict
   fails on it.
5. A skipped job is green. A job that the event's policy made inapplicable
   says so; a job that is still running is not green yet.

## Rationale

The gap was not that the branch protection was too small. It was that a lane
without a verdict has nothing to say about a commit: the merge asked two
questions (are the required contexts green?) and the E2E lane had no answer
to either of them, so its red run was not a refusal — it was silence. A
verdict that is required and green is the only thing that turns silence into
an answer.

The verdict, not the shard, is the unit of the decision. A shard is red when
a flow failed, and the repository has accepted four failing flows in the
smoke scope on purpose; a merge gate that read the shards would either block
on accepted debt or ignore a real failure, and it would have to guess which
one it was looking at. The verdict already makes that distinction — it knows
the floor and the cause registry — so the gate reads what the verdict says.

The promotion script reads the whole run rather than the branch's list alone
because the branch's list is a policy somebody can forget to update, and the
script is the last thing between a red commit and a release. The list is the
policy; the script is the belt to that policy's braces.

## Consequences

- Every pull request into `main` now starts a Maestro run: four shards, one
  shared APK, roughly half an hour of runner time. That is the price of a
  promotion that can be trusted, and the price was already being paid on
  every push to `main`.
- `main` demands six contexts. A pull request into `main` that has no E2E
  run cannot be merged — and it cannot get one without a new commit, because
  the `opened` event is what starts the lane.
- Issue #721 (the E2E lane is advisory) is narrowed, not reversed: the lane's
  internals stay advisory, and its verdict is a gate.
- The promotion script refuses on a check that is still running, so a merge
  during a run is refused rather than half-judged.

## Links

- Issue #721 (the E2E lane is advisory by design)
- `docs/decisions/2026-12-17-the-ci-gate-is-the-only-verdict.md`
- `docs/decisions/2026-12-24-the-delete-threshold-is-a-quarter-of-the-row-width.md`
- `docs/architecture/ci.md`, `docs/architecture/registering-a-gate.md`
- `docs/how-to/release.md`
- `.github/pkl/workflows/e2e.pkl`, `scripts/release/promote.py`
