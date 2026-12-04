---
title: The preflight enforces the hk lockstep, and a missing pin is an error
date: 2026-12-04
status: accepted
tags: [tooling, ci, gates]
---

# The preflight enforces the hk lockstep

## Context

The version of `hk` is written in two places in the tree: `mise.toml` pins the
tool the developer installs, and `hk.pkl` amends the plugin the hooks load.
Both have to name the same version — a hook that runs a different `hk` than
the one the local toolchain installed produces verdicts nobody can reproduce.

The preflight (`scripts/ci/preflight-gate-tools.py`) is the place where that
agreement is checked, next to the check that every tool the gate suite shells
out to is actually installed.

The check existed in the Bash predecessor, and it only fired when **both**
pins were present:

```bash
if [ -n "$hk_mise" ] && [ -n "$hk_pkl" ] && [ "$hk_mise" != "$hk_pkl" ]; then
```

So a pin that was missing, empty or not a version at all was not a mismatch —
it was silence. The silence was the expensive case: a renamed or emptied pin
in one file disabled the check instead of failing it, and the divergence
surfaced later as a hook that behaved differently from the toolchain.

## Idea

Make the lockstep a contract with one success case and no silent cases:
**both pins present, both parseable as versions, and equal**. Every other
outcome is a failure that names the file and the value it found.

## Decision

**The preflight fails on anything but an exact, well-formed match.**

- Success: `mise.toml` and `hk.pkl` both carry a version, both parse as
  `v?MAJOR(.MINOR)*`, and the two are equal. The check prints the agreed
  version on stdout and the preflight exits 0.
- Mismatch: the versions differ — the message names both files and both
  values, and the exit code is 1.
- Missing pin: one of the files carries no version at all — the message says
  which file is missing it, and the exit code is 1.
- Malformed pin: the value is not a version — the message names the file and
  the offending value, and the exit code is 1.

The version comparison lives in the preflight, next to the tool checks it
already performs; no second script owns the same pins.

**The lockstep is tested through `main()`.** The test drives the preflight as
a subprocess with a stub toolchain on `PATH`, and asserts the exit code and
the message for each of the four cases above. A test that only compared two
strings read from the tree proved that the files were read — not that a
divergence fails anything — so the behaviour, not the parsing, is what the
test pins down.

## Rationale

- **A missing copy is a divergence too.** The old condition treated "only one
  pin is there" as "nothing to compare", which is the one state a renamed
  pin produces. Failing on it costs a diagnostic on a broken tree and saves a
  hook that runs a different `hk` than the toolchain.
- **One success case is easier to reason about than a set of tolerated
  cases.** "Both pins present, valid and equal" is checkable by reading the
  message; the previous rule had three shapes of silence.
- **The check belongs where the toolchain is verified.** The preflight already
  answers "is the gate tooling in the state the gates assume?", and the
  version agreement between two pinned files is part of that answer. Splitting
  it into its own script would create a second place where the pins are read.
- **Behaviour over parsing.** The preflight is a gate: what matters is the
  exit code a CI job sees. Asserting on the exit code of `main()` is what
  makes the check real, and the stubs make the surrounding tool checks
  satisfied so that the lockstep is the only variable under test.

## Consequences

- A checkout without `mise.toml` or without `hk.pkl` now fails the
  preflight instead of skipping the check. That is the intended change: both
  files are part of the pinned toolchain.
- A malformed version is reported as a malformed version, not as a mismatch —
  the message distinguishes "the value is not a version" from "the two values
  differ".
- The preflight test needs a stub toolchain on `PATH` to reach the lockstep
  check; the fixture provides one, and that is also what makes the
  "versions agree → exit 0" case observable.
- The pins themselves are unchanged: `mise.toml` and `hk.pkl` still name
  the same `hk` version as before. Only the enforcement changed.

## Links

- `scripts/ci/preflight-gate-tools.py` — the check
- `scripts/tests/test_preflight_gate_tools.py` — the behavioural tests
- `docs/decisions/2026-10-20-the-toolchain-pins-live-in-one-file.md` — the
  earlier decision that a pin written twice is a pin that will diverge
- `docs/decisions/2026-12-04-the-shell-surface-has-a-disposition.md` — the
  disposition of the shell entrypoints this preflight replaced
