#!/usr/bin/env bash
# check-yaml-syntax.sh — every tracked YAML file is structurally valid.
#
# The files are the ones git tracks, not the ones on disk: an untracked file
# is a scratch file, and a scratch file is not what CI will read.
#
# yamllint is named explicitly because its absence is not a pass either — the
# command would fail with "command not found", which reads like a broken
# repository rather than a missing tool.
set -uo pipefail

exec bash -c 'git ls-files -z -- "*.yml" "*.yaml" | xargs -0 -r yamllint -c .yamllint.yml'
