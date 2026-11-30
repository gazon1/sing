---
title: "Worktree-scoped Git config hooks replace shared core.hooksPath"
date: 2026-11-30
tags: [git, hooks, worktree, tooling, hk]
status: accepted
supersedes: 2026-10-19-core-hookspath-absolute-only
---

## Context

The repository declares `pre-commit`, `post-checkout`, and `post-merge` workflows in `hk.pkl`, but hook installation still used `just setup-hooks` to write a shared `core.hooksPath` (absolute or relative) into Git config. That duplicated hook management and conflicted with worktree isolation: a shared absolute `core.hooksPath` made every worktree run another checkout's hooks, and `hk install` was not worktree-safe in the pinned hk 1.23.0 / tested 2.14.0 configurations.

Git 2.54 introduced repository-local config hooks (`hook.<name>.command` + `hook.<name>.event`) in `config.worktree` when `extensions.worktreeConfig=true`. Git appends hook arguments to the configured command; hook stdin is preserved. This repository requires Git >= 2.54 for hook installation and enforces the minimum in `just setup-hooks` and `scripts/check-hooks-path.py`.

## Idea

1. **Keep shared `core.hooksPath=.githooks`.** Simple, but one shared config value still couples worktrees and the old absolute-path defect reappears when a path is absolute.
2. **Use `hk install` per worktree.** hk 1.23.0 failed in linked worktrees (`.git` file / gitdir hooks path error). hk 2.14.0 config install wrote to shared config in a worktree test and generated a `--from-hook` pre-commit command incompatible with its `run pre-commit` CLI.
3. **Install Git config hooks in each worktree's `config.worktree`.** Repo-local, worktree-scoped, no shared hooksPath, no global git config. Hooks run through the repository's existing `.githooks/` scripts and hk/task machinery.

## Decision

Install required hooks as worktree-scoped Git config hooks in each checkout's own `config.worktree`:

- `extensions.worktreeConfig=true` in shared config (inert switch).
- `hook.hk-pre-commit.command = bash .githooks/pre-commit`, event `pre-commit`.
- `hook.hk-post-checkout.command = bash .githooks/post-checkout`, event `post-checkout`.
- `hook.hk-post-merge.command = bash .githooks/post-merge`, event `post-merge`.
- `hook.hk-pre-push.command = bash .githooks/pre-push`, event `pre-push`.

`.githooks/pre-push` remains the specialized hook: it consumes pushed-ref stdin and evaluates pushed commit trees via temporary worktrees. `post-checkout` and `post-merge` wrappers invoke their task scripts directly, preserving git hook arguments; hk 1.23.0 did not forward hook args through `hk run post-*` in experiments.

`just setup-hooks` installs this worktree-scoped config, removes obsolete shared `core.hooksPath=.githooks` or the checkout's own `.githooks` path, and keeps SSH keepalive setup as separate shared-config behavior. `scripts/doctor.sh --fix`, `scripts/setup-worktree.sh`, and checkout invariants were updated to the same model.

## Rationale

Config hooks give worktree-local hook installation without hk install's worktree incompatibilities and without shared `core.hooksPath` coupling. Keeping hook scripts in `.githooks/` preserves existing hook behavior and makes the pre-push stdin/ref semantics explicit. SSH keepalive remains separate because it is connection hardening, not hook installation.

## Consequences

- Hook installation is per worktree: fresh clone and linked worktrees must run `just setup-hooks` / `scripts/setup-worktree.sh`.
- `core.hooksPath` is obsolete for this model; shared absolute hooksPath is a defect, and shared `.githooks` hooksPath is removed by setup.
- `check-hooks-path.py` is now a blocking gate that validates required hooks in `config.worktree`; it skips in CI where worktree hooks are not installed.
- `check-checkout-invariants.py` validates worktree hook installation outside CI and still rejects shared absolute hooksPath.
- Pre-push behavior remains in `.githooks/pre-push`; do not route pushed-ref stdin through a wrapper that loses stdin/args semantics.
- Post-checkout/post-merge task scripts receive git hook args directly; do not reintroduce `hk run post-* "$@"` unless hk forwards args.

## Links

- #3261
- `justfile` (`setup-hooks`)
- `scripts/check-hooks-path.py`
- `scripts/check-checkout-invariants.py`
- `scripts/doctor.sh`
- `scripts/setup-worktree.sh`
- `scripts/src/sgate/gate_controls.py`
- `docs/decisions/2026-10-19-core-hookspath-absolute-only.md`
