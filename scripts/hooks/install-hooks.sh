#!/usr/bin/env bash
# Install this repository's Git hooks into this worktree.
#
# The hooks are tracked files: every worktree of this repository carries its own
# .githooks directory. Git resolves a RELATIVE core.hooksPath against the top
# level of the work tree it runs in, so the value '.githooks' names the hooks of
# the worktree the command happens in, and of no other. An absolute path would
# name one checkout's hooks for every worktree — a directory that can be moved
# or deleted while the setting stays behind.
#
# The value is written twice on purpose:
#
#   * the SHARED value is what a worktree created later inherits, so a new
#     worktree has its hooks without anybody running a command in it;
#   * the WORKTREE value pins this worktree's own, so a later change to the
#     shared one cannot reach in here.
#
# Both hold the same relative path, so no worktree can point at another
# checkout's hooks.

set -euo pipefail

ROOT="$(git rev-parse --show-toplevel)"
cd "$ROOT"

# The hooks this repository needs. Git runs NO hook at all when the path does
# not resolve, and it says nothing about it — a missing hook is silence, not a
# failure, and silence reads as a green run.
REQUIRED_HOOKS=(pre-commit post-checkout pre-rebase)
for hook in "${REQUIRED_HOOKS[@]}"; do
    if [[ ! -x ".githooks/$hook" ]]; then
        echo "ERROR: .githooks/$hook is missing or not executable." >&2
        exit 1
    fi
done

# 'git config --worktree' needs this extension, and it is a repository-wide
# switch: it decides where Git reads core.bare and core.worktree from. It is
# switched on here, before the first per-worktree write, because that write is
# refused without it.
git config extensions.worktreeConfig true

# The shared default: relative, so every worktree resolves its own hooks.
# Writing it also replaces a legacy absolute value, which is what used to
# point every worktree at one checkout.
git config --local core.hooksPath .githooks

# This worktree's own value.
git config --worktree core.hooksPath .githooks
echo "core.hooksPath -> .githooks (relative: each worktree resolves its own hooks)"

# The SSH keepalive belongs to the SHARED config: it is harmless everywhere,
# and a per-worktree copy would have to be applied by hand in every worktree.
# Only set it when the shared config has no core.sshCommand: a configured
# value may carry a different binary, a port or an identity, and overwriting
# it would break the push in a way nobody would read as this.
if [[ -z "$(git config --local --get core.sshCommand || true)" ]]; then
    git config --local core.sshCommand \
        "ssh -o ServerAliveInterval=30 -o ServerAliveCountMax=10"
    echo "core.sshCommand -> ssh with a keepalive (a long transfer must not outlive the connection)"
else
    echo "core.sshCommand already configured -> left alone (it may carry a binary, port or identity)"
fi
