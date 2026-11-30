#!/usr/bin/env bash
# post-checkout tasks
set -euo pipefail

ROOT="$(git rev-parse --show-toplevel)"
cd "$ROOT"

# Args from git: $1 previous HEAD, $2 new HEAD, $3 1 for branch checkout, 0 for file checkout.
if [[ "${3:-0}" != "1" ]]; then
    exit 0
fi

# Run only when DIGEST.md exists locally (repo was cloned before it was gitignored)
if [[ -f "docs/decisions/DIGEST.md" ]]; then
    echo "=== Post-checkout: regenerating DIGEST.md ==="
    python3 scripts/refresh-decisions-digest.py
fi

# Prepare this worktree's private Gradle user home.
if ! home="$(./scripts/setup-gradle-home.sh 2>&1)"; then
    echo "post-checkout: could not set up the private Gradle user home:" >&2
    echo "$home" >&2
    echo "post-checkout: builds still work, but they will share ~/.gradle with other worktrees." >&2
    exit 0
fi

if [[ "${1:-}" =~ ^0+$ ]]; then
    echo "=== Post-checkout: new worktree, Gradle user home at $home ==="
    echo "    Use ./gw instead of ./gradlew, and ./gw --stop instead of ./gradlew --stop."
fi
