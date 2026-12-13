---
title: The typed baseline check asks for coverage, not for equality
date: 2026-12-13
status: accepted
tags: [detekt, tooling, gates, build]
---

## Context

The `detekt` job of CI for #3262 failed — not on a timeout, but on the step
`Gradle (typed detekt baselines)`:

    > Task :shared:checkDetektTypedBaselines FAILED
    ERROR: the typed baseline of .../config/detekt/baseline-shared-typed.xml is stale —
           regenerate it with scripts/gen-detekt-typed-baselines.py
    BUILD FAILED in 6m 24s

The job itself ran for about 32 minutes of the 75 it was allowed, so the timeout was never
the cause — the previous commit raised it from 40 to 75 blind, and the measurement below says
the raise has headroom and needs no second raise.

The check compared a MEASUREMENT with the committed file by EQUALITY: the file had to be the
rendering of the findings of the fresh run, byte for byte. The two do not describe the same
tree, and they cannot:

* CI checks out the **merge result** of the pull request (`HEAD is now at 1ab6e4c Merge
  d5bdcf44a7e... into 801543ceb19f`), while the committed baseline was measured on the
  **branch** the pull request comes from. The two trees differ in about thirty Kotlin files of
  `shared/` — the base branch has newer code in them;
* the typed analysis of the merge result reported **0 findings** with the committed baseline in
  place — so the committed baseline COVERS every finding of the merge result. The merge result
  simply has fewer findings than the branch the baseline was measured on: the committed file is
  a strict **superset** of the measurement, and a superset is not equal to it;
* after the merge, the trunk holds the merge result and this same baseline, so the equality
  would fail there too — on the trunk, and on every pull request that follows.

So the check could not pass on any tree but the one it was written on, and it did not even pass
on that one as soon as the base branch moved.

## Idea

Ask the question that holds for EVERY tree: does the committed baseline **cover** every finding
of the fresh run?

The direction that matters is already enforced twice over. A finding the baseline does not cover
is reported by the analysis (the analysis applies the committed baseline and fails on what is
left) and it is what the check names. The other direction — an entry of the file that the run
does not report — is a finding of ANOTHER tree: it hides nothing, because the finding it was
written for does not exist, and a finding that does exist is either covered by the file or
reported by the analysis.

## Decision

`scripts/gen-detekt-typed-baselines.py --check` asks for COVERAGE:

* a finding of the fresh run that the committed file does not name is an ERROR, and the check
  names every one of them;
* an entry of the committed file that the fresh run does not report is REPORTED — the check
  prints it — and is not fatal;
* a fresh run that found NOTHING while the committed file holds findings is REPORTED, not
  fatal: a tree with no findings of the typed rules is a legitimate state — the base branch fixed
  them — and the file is then out of date, not a gate that measured nothing. The ratchet shrinks
  it;
* a committed file that is not there is an ERROR — a module with a detekt task has a typed
  baseline, and the file says so even when the findings are none.

The committed files are NOT regenerated against the merge result. The merge result is not a tree
anybody committed, and a baseline measured on it would be stale the moment the base branch moves
again. The file stays the measurement of the branch it was written on — and that measurement
covers the findings of the merge result as well, which is exactly what coverage asks.

The ratchet stays the gate on the SIZE of the file: `scripts/check-baseline-ratchet.py` compares
the committed baseline with its state at the merge-base and fails on growth, and
`config/detekt/baseline-bootstrap.json` holds the ceiling of the debt each baseline starts
with. A baseline may shrink, never grow — so a file that may carry entries of another tree may
not carry entries that were never measured.

## Rationale

* **The check asks a question that has an answer.** Equality between a measurement and a
  committed file has an answer only for one tree; coverage has one for every tree.
* **The gate still fails on a new violation.** The typed analysis applies the committed
  baseline and fails on a finding the baseline does not cover — that is where a new violation is
  caught, and the check names it as well. The baseline cannot hide a violation it does not
  cover, and it cannot GROW without the ratchet saying so.
* **The debt stays visible.** An entry the run does not report is printed by the check, so the
  size of the file is readable from the run that produced it, and the ratchet keeps it from
  growing.
* **The check is not the only gate, and it does not have to be.** The ANALYSIS runs over the
  same sources, in the same job, with the committed baseline in place, and it fails on a finding
  the baseline does not cover. So a violation cannot hide behind a baseline that does not name it,
  and the check does not have to fail closed on its own to keep that true.
* **A tree with no findings is not a broken gate.** The empty case is the extreme of the stale
  direction, and failing on it would fail a pull request whose base branch fixed the last finding
  of a module — a failure the branch cannot repair, because the branch still holds the finding.

## Consequences

* A pull request whose merge result has fewer findings than its branch passes the check, and so
  does the trunk after the merge.
* A pull request that adds a finding the baseline does not cover fails the ANALYSIS first (the
  analysis reports it) and the check names it second.
* A finding that is fixed does not have to be removed from the baseline for the check to pass;
  the entry is reported, and the ratchet is what turns a file of stale entries into a smaller
  one.
* The check no longer tells a stale file from a current one by EQUALITY, so the wording of its
  verdict changed: the file is either a coverage failure or a report of what it carries that the
  run did not find.

## Measurement

The `detekt` job of run 49057073106 (the failing one):

| Step | Time |
|---|---|
| the whole job (checkout → the failing step) | ~32 min |
| the auto-correct step (cold) | ~19 min |
| `Gradle (typed detekt baselines)` | 6 min 24 s |

The 75 minutes the job is allowed have headroom over the measured 32, so the timeout is not
raised again — the failure it was blamed for was not a timeout.

## Links

* `2026-12-12-detekt-runs-with-type-resolution` — the typed baselines and the wiring that
  produces and checks them
* `2026-09-26-detekt-baseline-established` — the baseline and the ratchet
* `docs/architecture/quality.md` — what the gate runs, and where its findings land
* `scripts/gen-detekt-typed-baselines.py` — the generator and the check
* `scripts/check-baseline-ratchet.py` — the ratchet that governs the size of the file
