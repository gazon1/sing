#!/usr/bin/env bash
# post-checkout tasks: give this worktree its own Gradle user home
#
# Provisioning the Gradle home is the only thing a checkout has to do for this
# repository: the tree is built in several linked worktrees at once, and one
# shared home would make them fight over the daemon and the caches.
#
# What a checkout does NOT have to do is regenerate the decisions digest. The
# digest is generated documentation, not a prerequisite for a checkout; running
# its generator on every branch switch adds latency and lets a documentation
# problem fail a checkout that was fine. `just rd` regenerates it, on purpose.

set -euo pipefail

ROOT="$(git rev-parse --show-toplevel)"
cd "$ROOT"

# Only provision when checking out a branch (not an individual file).
# $1 = previous HEAD, $2 = new HEAD, $3 = 1 if checking out branch, 0 if checking out file
if [[ "${3:-0}" != "1" ]]; then
    exit 0
fi

# Prepare this worktree's private Gradle user home.
if ! home="$(./scripts/setup-gradle-home.py 2>&1)"; then
    echo "post-checkout: could not set up the private Gradle user home:" >&2
    echo "$home" >&2
    echo "post-checkout: builds still work, but they will share ~/.gradle with other worktrees." >&2
    exit 0
fi

if [[ "${1:-}" =~ ^0+$ ]]; then
    echo "=== Post-checkout: new worktree, Gradle user home at $home ==="
    echo "    Use ./gw instead of ./gradlew, and ./gw --stop instead of ./gradlew --stop."
fi
