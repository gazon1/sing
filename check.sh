#!/usr/bin/env bash
# check.sh — the local verification loop.
#
# The steps are declared in `hk.pkl`, in the `check` hook: this file no longer
# says WHAT to check. It maps a lane to a profile, runs the loop, and reports
# what the loop cost.
#
# The same declaration is what CI can run with `hk check --all`
# (https://hk.jdx.dev/ci.html). See
# docs/decisions/2026-11-06-check-sh-is-an-entry-point-over-tested-scripts.md.
#
# The steps that need a device are not here: they are the `device` hook, run
# with `hk run device`. Their failure is not this loop's verdict, and CI does
# not run them.
#
# Usage: ./check.sh               # the whole loop
#        ./check.sh --fast        # the fast lane: only the checks this change can break
#        ./check.sh --affected    # the full loop over the tests this change can break
#
# NOTE: no --no-daemon here on purpose. A warm Gradle+Kotlin daemon keeps
# incremental compilation across runs; --no-daemon forces a cold JVM every time.
#
# Gradle is invoked through ./gw, which gives this worktree a private
# GRADLE_USER_HOME (its own daemon registry) while keeping the module cache and
# the toolchain shared. See docs/decisions/2026-10-04-gradle-daemon-isolation.md

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

# Toolchain: install the external binaries mise pins (actionlint, shellcheck, ...).
# Optional: a checkout without mise keeps using whatever is already on PATH.
if command -v mise >/dev/null 2>&1; then
    mise install --quiet || true
fi

# Python tools come from the checkout-local uv project. Put its bin first so
# every hk step and the scripts they spawn use this checkout's environment.
if ! command -v uv >/dev/null 2>&1; then
    echo "uv is required; run 'mise install' first." >&2
    exit 1
fi
uv sync --project scripts/src --group docs --locked
export PATH="$ROOT/scripts/src/.venv/bin:$PATH"

YELLOW='\033[1;33m'
GREEN='\033[0;32m'
RED='\033[0;31m'
NC='\033[0m'

# ── The lanes ─────────────────────────────────────────────────────────────────
#
# Which steps belong to which lane is declared in `hk.pkl` with profiles. This
# file picks one and passes it; it does not name a step.
LANE=full
for arg in "$@"; do
    case "$arg" in
        --affected) LANE=affected ;;
        --fast) LANE=fast ;;
        *)
            echo "unknown option: $arg" >&2
            echo "usage: ./check.sh [--affected] [--fast]" >&2
            exit 64
            ;;
    esac
done

# ── What this loop costs ──────────────────────────────────────────────────────
#
# The cost of the local loop is the sum of decisions nobody priced. hk records
# the wall time of every step it runs and writes that record to the file
# $HK_TIMING_JSON names — after the hook, whether it passed or failed, so a
# step that broke the build still costs the time it took. The cost report
# reads that record as it is; nothing here translates it.
#
# The fast lane measures itself into its own file. The full loop's record is
# what the cost report publishes, and a fast run must not overwrite the
# measurement of the loop it is not.
COST_DIR="$ROOT/build/diagnostics"
if [[ "$LANE" == "fast" ]]; then
    COST_FILE="$COST_DIR/fast-lane-steps.json"
else
    COST_FILE="$COST_DIR/cycle-steps.json"
fi
mkdir -p "$COST_DIR"
rm -f "$COST_FILE"
export HK_TIMING_JSON="$COST_FILE"

echo -e "${YELLOW}=== check.sh [$LANE lane] — the steps are declared in hk.pkl ===${NC}"

# `--jobs 1` is not a performance choice -- it is a correctness one.
#
# hk splits the file list of a step into batches (auto-batching: 1 MB of file
# content per batch) and runs the batches in parallel. The check steps below
# are not file-scoped -- they run the same command whatever the batch is -- so
# a batch is a second copy of the whole step. Two Gradle invocations at once,
# in one project, corrupt each other's intermediates: the lane fails with
# `java.io.EOFException` on a test task, `Unable to delete directory`, or a
# missing `processDebugMainManifest` output -- and the failing step is a
# different one on every run.
#
# One batch at a time removes the second copy. CI is not affected: it declares
# its own checks (ADR docs/decisions/2026-12-04-ci-declares-its-own-checks.md)
# and runs each Gradle task once.
hk check --all --profile "$LANE" --jobs 1 || {
    echo -e "${RED}the ${LANE} lane FAILED — see the step named above${NC}"
    exit 1
}

echo ""
echo -e "${YELLOW}=== what the loop cost ===${NC}"
# The report, not a verdict: it names what got slower than the recorded
# baseline and exits zero either way.
uv run --project scripts/src --group docs sgate gate-costs

echo ""
echo -e "${GREEN}=== ALL CHECKS PASSED ===${NC}"
