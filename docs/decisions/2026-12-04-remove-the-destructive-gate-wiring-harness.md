---
title: Remove the destructive gate-wiring and sabotage harness
status: accepted
date: 2026-12-04
tags: [ci, gates, testing]
---

# Remove the destructive gate-wiring harness

## Context

The gate suite had a meta-gate about itself: `scripts/check-gate-wiring.py`. It
answered ten questions (Parts A–J). Two of them were real product and build
invariants:

- **Part C** — a Gradle check task must be *capable* of failing. A module whose
  detekt task sets `ignoreFailures = true` reports success whatever it finds, and
  the workflow still lists the command, so the step looks enforced while nothing
  can fail it.
- the kover verify rules must be held to a usable floor (`_KOVER_MIN_FLOOR`), so a
  floor cannot be lowered to a number that measures nothing.

The other eight were about the wiring framework itself: is every gate reachable
from a surface, does every gate carry a control, do the registry and the shell
registry agree, is the parity table current.

The proof was destructive. A **control** was a mutation of the working tree: the
harness edited a source file or `ci.yml`, ran the gate, expected it to fail, and
restored the file. `sgate run-all --with-controls` ran that phase in CI, and the
`Gates are wired and can fail` step ran the harness on every push. Two things
followed from that shape:

- a control that stopped matching its anchor was reported as a *passing* control —
  the defect it existed to catch was invisible to the framework that existed to
  catch it;
- the phase needed the gate scripts' own JUnit XML to know what had run, so a CI
  job depended on a test report to execute gate controls.

## Idea

A gate's proof does not need a second registry, a mutation phase and an artifact.
It needs a test that plants the defect the gate exists to catch — a test that lives
beside the gate. The two real invariants did not need the harness either: one is a
fact about a build file, readable without touching it, and the other was already
enforced by a registered gate.

## Decision

- Retire the harness and everything that carried it: `scripts/check-gate-wiring.py`,
  its `Control`/`Edit` declarations, the control registries and appliers, the
  control-only support modules, the `--with-controls` execution path, and the CI
  conditions and steps that drove them.
- Keep the two real invariants, in the gates that already exist:
  - `scripts/check-detekt-registrations.sh` refuses any module whose detekt task
    sets `ignoreFailures = true`. Reading the flag is the whole check — mutating
    the tree to learn it was a mutation of the tree.
  - the kover floor needed no new code: `scripts/check-coverage-floor-declaration.py`
    already reads the minimum from the registry and holds every module-bound floor
    to it.
- Keep the behaviour tests of the retained tools, and delete only the tests whose
  subject was the retired framework.
- Say it differently from now on: a gate's proof is *a test that breaks it*, not
  a *positive control*.

## Rationale

- A control measures a doctored tree. A gate handed a doctored file proves
  something about the doctored file, and a failure in that phase is a failure of
  the harness, not of the code under review.
- The harness needed a parallel declaration of every gate's test. That second
  declaration was the thing that rotted: it drifted from the tests, and the
  framework could not see the drift without a third mechanism.
- The invariants that mattered were readable. Replacing a destructive proof with a
  readable one costs nothing and fails less often for the wrong reason.

## Consequences

- No CI job mutates source files to prove a static gate can fail, and the gate
  suite no longer depends on a JUnit report to run a gate.
- The gates that check the build files keep their proofs; the ones that only
  proved the harness are gone.
- The gate suite's own tests still run in the `Gate tooling` job and still publish
  their report — nothing depends on that report any more.
- The wider teardown of `sgate run-all`, the placement manifest and the generated
  shell registry is tracked separately (#3351, #3352; #3354 is the parent).

## Links

- Issue #3349
- `docs/decisions/2026-10-15-kover-floor-lives-in-the-build-file.md`
- `docs/architecture/registering-a-gate.md`
- `scripts/check-detekt-registrations.sh`
- `scripts/check-coverage-floor-declaration.py`
