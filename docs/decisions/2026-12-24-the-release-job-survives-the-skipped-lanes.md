---
title: 'The release job survives the skipped lanes of the gate'
date: 2026-12-24
status: accepted
tags: ['release', 'ci', 'tooling']
---

# The release job survives the skipped lanes of the gate

## Context

The production release is a job of `ci.yml` that calls the reusable workflow
`semantic-release.yml` with `publish: true`. Its condition was

```
needs.ci-gate.result == 'success' && github.event_name == 'push' && github.ref == 'refs/heads/main'
```

The condition reads the gate's own conclusion, which is the verdict the
repository wants (ADR `2026-12-17-the-ci-gate-is-the-only-verdict.md`). On the
push of 2026-12-24 (run 51643634743) the gate concluded `success` at 18:41:52Z
and the release job was evaluated at 18:41:54Z — and was **skipped**. No tag,
no release, no build. The same happened to the first promotion (run
51551987351), and `scripts/release/promote.py` reports that the reusable
workflow has never run at all.

The condition is not wrong. It is **unreachable**: GitHub propagates a
skipped job through the `needs` graph, and a job whose ancestor was skipped
is skipped too unless its own condition says `always()`. The gate has skipped
ancestors on every push to `main` — `detekt`, `toolchain`, `quick` and
`pr-title` are pull-request lanes — and the gate escapes them with its own
`always()`. The release job did not, so it inherited the skip of lanes it
never sees and never ran, with the gate green next to it.

The behaviour was reproduced in isolation on a scratch branch. A gate with a
skipped lane is green; its caller is skipped without `always()` and runs with
it (run 51647889389 and its neighbours). The same run shows what `always()`
alone would mean: a caller that says `always()` and nothing else runs after a
**red** gate — which would publish from a broken commit.

## Idea

Two different questions are mixed in one condition: *may this job run at all*
and *was the gate green*. GitHub answers the first question from the `needs`
graph — and the graph of a push to `main` is full of skips — and the second
question only the gate can answer. `always()` answers the first, and the
gate's conclusion answers the second.

## Decision

**The release job's condition opens with `always() && !cancelled()` and keeps
the gate's conclusion as its verdict.**

```
if: ${{ always() && !cancelled() && needs.ci-gate.result == 'success' && github.event_name == 'push' && github.ref == 'refs/heads/main' }}
```

- `always()` — the job may run even though the graph above the gate carries
  skips. It says nothing about the verdict; it only stops the inherited skip
  from reaching the job.
- `!cancelled()` — a cancelled run publishes nothing. A cancelled gate is not
  a green gate, and the release of a cancelled promotion is not a release.
- `needs.ci-gate.result == 'success'` — the verdict, unchanged. A red gate
  still means no release, and `always()` does not soften it: a job that says
  `always()` alone would publish from a red gate, which is why the conclusion
  stays in the condition.

The verdict about a commit is still the gate's. Nothing was moved into the
called workflow and nothing was moved into the Checks API: the publisher keeps
its own independent verification (ADR `2026-12-17`), which is what makes the
second line of defence a defence and not a second authority.

## Rationale

The release is the only job of the repository whose absence is silent. A red
lane is visible, a failed gate is visible, a skipped release job is a green
run with a missing release — the reader of the run sees nothing wrong, and
the version that was planned is never published. So the condition of that job
has to be the one condition in the pipeline that cannot be skipped by
accident, and it has to be checked rather than assumed: the failure of this
one was invisible for two promotions.

`always()` is a blunt word, and it is the right word here only because the
verdict is stated separately and explicitly in the same condition. The two
halves are checked against each other: `always()` alone publishes from a red
gate (measured), the condition without `always()` never publishes at all
(measured), and the condition with both publishes exactly when the gate is
green (measured).

The `needs` graph of a push to `main` is not going to become free of skips: the
pull-request lanes are skipped by their own conditions, by design. A condition
that depends on the graph staying free of skips is a condition that will be
skipped again the next time a lane joins them.

## Consequences

- The release of a push to `main` runs whenever the gate is green — which is
  what the pipeline always meant to do.
- A red gate still produces no release, and the release job of a red push is
  visible as skipped next to a red gate.
- A cancelled run publishes nothing.
- The gate's own skip policy (ADR `2026-12-17`) stays the single place that
  decides which skipped lane is acceptable on which event.

## Links

- `.github/pkl/workflows/ci.pkl` — the `release` job of `ci.yml`.
- `.github/pkl/workflows/semantic-release.pkl` — the called workflow.
- `docs/decisions/2026-12-17-the-ci-gate-is-the-only-verdict.md`
- `docs/decisions/2026-12-16-semantic-release-owns-the-version-tag-and-notes.md`
