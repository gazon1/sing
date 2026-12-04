#!/usr/bin/env bash
# check-actionlint.sh — the GitHub Actions workflows are valid.
#
# actionlint reads the workflows and checks them: the syntax, the expressions,
# the action inputs, and the shell in every `run:` block (through shellcheck).
#
# shellcheck is named explicitly, and its absence is a failure. actionlint
# DISABLES its shellcheck integration when the binary is not found, without
# saying so: green on a developer machine with no shellcheck, red on a runner
# that has one, same code. A check that is quieter on one machine than on
# another is not a check.
#
# The scripts it checks are the workflows themselves, so this is the same
# subject for CI and for the local loop: one command, one verdict.
set -uo pipefail

command -v shellcheck >/dev/null || {
  echo "shellcheck is not on PATH; actionlint would silently skip its shellcheck pass and lint less than CI does" >&2
  exit 1
}

exec actionlint -shellcheck="$(command -v shellcheck)" .github/workflows/*.yml
