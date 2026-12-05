---
title: The installer never clears a venv it cannot prove is its own
status: accepted
date: 2026-12-05
tags: [tooling, gates, python]
---

# The installer never clears a venv it cannot prove is its own

## Context

`scripts/ci/setup-local-tools.py` creates the venv the gate suite runs in and
installs the gate CLI into it as an editable install. The venv therefore
belongs to one checkout: a venv made in another worktree measures that other
checkout, and reports green about it.

The path comes from `SINGULARITY_TOOLS_VENV` when the developer names one, and
from `~/.venvs/singularity-todo-<checkout>` otherwise. The shell version this
installer came from asked the existing venv where its gate CLI came from, and
refused when the answer named another checkout. Otherwise it ran
`uv venv --clear` on the directory.

Two things were wrong with that check, and both were inherited from the shell:

- **An environment that says nothing was treated as one that says "mine".**
  The origin is empty when the venv holds no gate CLI at all, and the check
  only fired on a non-empty origin. So the origin proved nothing, and the
  venv was cleared anyway: `uv venv --clear` wipes the directory. A developer
  who pointed `SINGULARITY_TOOLS_VENV` at an environment of their own would
  lose it, and the script would report success.
- **Ownership was decided by a string prefix.** `origin.startswith(str(ROOT /
  'scripts' / 'src'))` says that `…/scripts/src-other` lies inside
  `…/scripts/src`. A directory whose name begins with the source root's name
  is not the source root.

## Idea

An existing environment may be cleared only when its owner is PROVED. An
environment that proves nothing is not cleared.

## Decision

- **Three states, not two.** `owned` — the gate CLI inside the environment
  comes from this checkout's `scripts/src`. `foreign` — it comes from
  somewhere else. `unknown` — there is no gate CLI inside, so nothing says
  whose the environment is.
- **Ownership is decided with paths.** `Path.is_relative_to()` on resolved
  paths, so a symlink into the source root counts and a name that merely
  begins with the source root's name does not.
- **Only an owned environment is cleared.** A foreign environment is refused,
  as before. An unknown environment is refused too — that is the new part.
- **A refusal does not destroy anything.** The way out is a path of its own
  in `SINGULARITY_TOOLS_VENV`, or removing the directory by hand.

## Rationale

- **The script must not delete what it cannot name.** Clearing a venv is
  destroying a directory of somebody's work. The script may only do that
  where it can say whose it is.
- **An empty answer is not a yes.** The old check skipped its own test when
  the probe answered nothing, and then did the destructive thing anyway.
- **A prefix is not a path.** The comparison was one `startswith` away from
  accepting a directory that has nothing to do with this checkout.
- **The refusal is already the pattern.** A venv that serves another checkout
  was refused rather than taken over; an unknown one belongs in the same
  bucket, not in the destructive one.

## Consequences

- **An interrupted install leaves a venv that must be removed by hand.** The
  installer refuses it, and says so. That is the price of not deleting
  what it cannot name.
- **A venv this checkout made is still taken over.** Its gate CLI comes from
  this checkout's `scripts/src`, so the normal re-run of the installer still
  refreshes it.
- **The gate suite's own venv is unaffected.** It holds an editable install
  of this checkout, which is the owned case.

## Links

- Issue #3370 — the migration that carried the installer over from Bash
- `scripts/ci/setup-local-tools.py` — the installer
- `scripts/tests/test_setup_local_tools.py` — the ownership tests
- `docs/decisions/2026-10-25-the-suite-measures-this-checkout.md` — the venv
  belongs to the checkout that installed it
