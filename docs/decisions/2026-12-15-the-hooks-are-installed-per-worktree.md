---
title: 'The hooks are installed per worktree, by a relative path, without hk install'
date: 2026-12-15
status: accepted
tags: ['tooling', 'hooks', 'git', 'worktree']
issue: '#3261'
supersedes: [2026-10-19-core-hookspath-absolute-only]
---

# The hooks are installed per worktree, by a relative path, without hk install

## Context

The repository declares its Git hooks through `hk`, but installed them through
`just setup-hooks`, which wrote `core.hooksPath` into the shared config. Two
installations, one truth, and the truth was in the wrong place.

The path itself was the harder part. The hooks are tracked files: every
worktree carries its own `.githooks` directory. A **relative** path is resolved
by Git against the top level of the work tree the command runs in, so
`.githooks` names the hooks of the worktree in question and of no other. An
**absolute** path names one checkout's hooks for every worktree — and that
checkout can be moved or deleted while the setting stays behind, which is what
the previous decision (`2026-10-19-core-hookspath-absolute-only`) chose on
the belief that relative paths did not work. They do: the premise that broke
them was the hooks living in one checkout, and they stopped living there when
`.githooks/` became tracked.

The other half of the question was the manager. `hk install` cannot be used
here: at the pinned version (1.23.0) it fails in a linked worktree, because
there `.git` is a file and not a directory. Git 2.56 does not run
config-based `hook.<name>.command` hooks either, so there is no second way in.
The hooks of this repository are plain scripts, and `hk` runs the *steps* of
the commit hook — it does not have to own the installation.

## Idea

1. One script installs the hooks, per worktree, with a relative path.
2. The value is written into the worktree's own config *and* into the shared
   config, and both hold the same relative path: the shared one is what a
   worktree created later inherits, the worktree one pins the worktree in
   hand.
3. The SSH keepalive stays where it was — in the shared config, written only
   when there is no `core.sshCommand` yet.

## Decision

- `scripts/hooks/install-hooks.sh` is the installation. `just setup-hooks`
  calls it, and it does nothing else.
- It refuses to install when `pre-commit`, `post-checkout` or `pre-rebase`
  is missing or not executable. Git runs no hook at all when the path does not
  resolve, and it says nothing about it.
- It switches `extensions.worktreeConfig` on, writes `core.hooksPath =
  .githooks` into the shared config and into this worktree's own config, and
  writes the SSH keepalive into the shared config only when there is no
  `core.sshCommand` to preserve.
- `hk install` is not used and not documented as a step.
- The checkout invariant gate reads the value back: it must be the relative
  `.githooks`, the directory must hold an executable `pre-commit`, and the
  shared config must not hold an absolute path — the value a worktree created
  later would inherit.

## Rationale

The hooks of a worktree are the hooks of that worktree. A relative path says
that in one word, and it keeps saying it after the repository is moved: no
absolute path survives a move.

Writing the value twice is not two truths. The shared value is a default for
worktrees that do not exist yet — without it, a worktree created tomorrow
would have no hooks and no `post-checkout`, and therefore no Gradle home,
until somebody remembered to install them there. The worktree value says
explicitly that this worktree's hooks are its own. Both hold the same string,
so no worktree can reach into another checkout.

The keepalive is not part of the hooks and never was: it is about the
connection to the remote, it belongs to the whole repository, and a value that
is already set may carry a binary, a port or an identity that this script has
no business replacing.

## Consequences

- A linked worktree never points at another checkout's hooks, and the checkout
  invariant gate says so out loud when one does.
- The installation is idempotent and is covered by
  `scripts/tests/test_setup_hooks.py`: a fresh repository, a legacy absolute
  path, an existing `core.sshCommand`, a second run, a linked worktree, a
  removed worktree and a missing hook.
- `hk` keeps the commit hook's steps; it does not install the hooks.
- The SSH keepalive is independent of the hook installation and is never
  overwritten.

## Links

- `scripts/hooks/install-hooks.sh`, `justfile` (`setup-hooks`)
- `scripts/check-checkout-invariants.py`, `config/checkout-invariants.json`
- `scripts/tests/test_setup_hooks.py`
- Issue #3261 (parent #3641)
