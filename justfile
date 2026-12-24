# =============================================================================
# Singularity Todo KMP — Build recipes
# Run `just --list` for all available commands.
# Run `just tests::check` before every commit.
#
# Module recipes: just <module>::<recipe>
#   just android::build release
#   just android::run serial=emulator-5554
#   just desktop::build deb
#   just desktop::run-headless
#   just tests::check
# =============================================================================

mod config   '.just/config'
mod android  '.just/android'
mod desktop  '.just/desktop'
mod tests    '.just/tests'
mod ci       '.just/ci'
mod scripts  '.just/scripts'
mod traceability '.just/traceability'
mod pkl-workflows '.just/pkl-workflows'

set shell := ["bash", "-uc"]
set unstable
# Recipe arguments reach the recipe as positional parameters, so an argument with
# a space stays one argument. The ADR CLI takes titles like "a title with
# spaces", and a recipe that re-splits them would write a different decision.
set positional-arguments := true

# ==============================================================================
# 🎯 DEFAULT
# ==============================================================================
[doc('Show available commands')]
default:
    @just --list --list-heading $'🎯 Available Commands:\n' --list-prefix '  • '

# ==============================================================================
# Super-aliases
# ==============================================================================

# ----- Android shortcuts -----
alias aapk   := android::build-debug
alias arel   := android::build-release
alias arun   := android::run
alias apush  := android::push-install
alias at     := android::test
alias al     := android::logs
alias adb-d  := android::devices
alias adb-stop := android::force-stop
alias sc   := android::store-capture
alias sr   := android::store-render

# ----- Desktop shortcuts -----
alias dr     := desktop::build-run
alias drh    := desktop::run-headless
alias ddist  := desktop::build-dist
alias dpkg   := desktop::build-deb
alias dinst  := desktop::install-deb

# ----- Tests shortcuts -----
alias tc     := tests::common
alias tj     := tests::jvm
alias tah    := tests::android-host
alias tdr    := tests::detekt-rules
alias tgates := tests::gate-scripts
alias tcheck := tests::check
alias tclean := tests::clean
alias tm     := tests::ui-maestro
alias gm     := tests::gate-maestro
# `ti` = the test impact map: "what does this change require?".
# The ADR that owns the map names this command, and a command a document
# names but the repository does not have is a command nobody runs.
alias ti     := tests::impact

# `gma` = gate-maestro with agenda (the common case).
# Just does not support named-arg style `gm tags=agenda`; this recipe
# exists so the two-argument form (`gma`) works instead of `gm agenda`.
[doc('Run gate-maestro with agenda tag (alias for `just gm agenda`)')]
gma:
    just tests::gate-maestro agenda
alias gate   := tests::gate

# ----- Lint shortcuts -----
alias lint       := tests::lint
alias lint-changed := tests::lint-changed
alias detekt-fix := tests::detekt-fix
alias mdcheck    := tests::rumdl
alias mdfmt      := tests::rumdl-fix
alias mdcheck-changed := tests::rumdl-changed
alias mdfmt-changed   := tests::rumdl-changed-fix

# ----- Docs shortcuts -----
alias docs-audit  := tests::docs-audit
alias docs-regen  := tests::docs-regen

# ----- Agent workflow evals -----
alias tcheck-evals := tests::tcheck-evals

# ----- OpenSpec -----
alias os-validate := scripts::os-validate

# ----- Backlog↔issues -----
alias issues-refresh := scripts::issues-refresh

# ----- Coverage shortcuts -----
alias coverage := tests::coverage

# ----- DB shortcuts -----
alias db-a   := android::db-schema
alias db-d   := desktop::db-schema

# ----- Spec-first traceability (scenarios → coverage/result matrices) -----
# Coverage is committed and CI-checked; results are a per-commit CI artifact.
# The long forms (`just traceability::trace-coverage-check`) stay available; the
# check variant is deliberately not aliased, so "did you check or just
# regenerate?" is visible in the command rather than in the diff.
alias trace-validate := traceability::trace-validate
alias trace-coverage := traceability::trace-coverage
alias trace-results  := traceability::trace-results
# Probe first, test second. Passing the scenario through as an argument rather
# than reading it from a file keeps the id in the shell history: a carrier queue
# walked id by id is then legible after the fact, and the generated probe's own
# header repeats it anyway.
alias trace-carrier  := traceability::trace-carrier

# ----- Scripts shortcuts -----
alias bench  := scripts::bench
alias rd     := scripts::refresh-decisions
alias baseline := scripts::baseline-composition

# ----- Workflow shortcuts -----
# The workflows under .github/workflows/ are generated from .github/pkl/. The
# generate recipe writes them; the check recipe only reports that they are
# stale, and that is the one CI runs.
alias workflows       := pkl-workflows::generate
alias workflows-check := pkl-workflows::check
alias workflows-test  := pkl-workflows::test
alias actions-lock    := pkl-workflows::lock

# ==============================================================================
# 🚀 Release — the promotion of dev into main, and what it starts
# ==============================================================================

# The promotion is a reviewed pull request with head `dev` and base `main`,
# merged with a MERGE COMMIT — never with a squash and never with a rebase.
# The reason is ancestry: the `dev` tip stays a parent of `main`, so the next
# promotion carries only what was added to `dev` after this one, and `dev` is
# never reset, rebased or deleted.
#
# There is deliberately no recipe that publishes, tags or creates a release by
# hand: the version belongs to semantic-release, and a person who can allocate
# a version by hand can also publish one that nobody planned. The normal
# sequence is:
#
#   just release-promote          # open (or show) the promotion pull request
#   just release-promote-merge N  # merge it — with a merge commit, after a confirmation
#   just release-watch <run-id>   # follow the run the merge started
#   just release-status           # or: read the state of the pipeline

[doc('Create or show the promotion pull request (dev -> main); it never merges')]
[group('release')]
release-promote:
    python3 scripts/release/promote.py promote

# The second argument is how the irreversible step is confirmed. It is empty
# by default, and then the recipe asks: `just release-promote-merge 42`. The
# unattended form is explicit: `just release-promote-merge 42 --yes`.
[doc('Merge the promotion pull request with a merge commit (asks before it merges)')]
[group('release')]
release-promote-merge pr confirm="":
    python3 scripts/release/promote.py merge "{{pr}}" {{confirm}}

[doc('Run the release policy without publishing it (no tag, no release)')]
[group('release')]
release-dry-run:
    python3 scripts/release/promote.py dry-run

[doc('Build the packages for a version without publishing them (e.g. 1.2.3)')]
[group('release')]
release-build-dry-run version:
    python3 scripts/release/promote.py build-dry-run "{{version}}"

[doc('Show the state of the release pipeline (read-only)')]
[group('release')]
release-status:
    python3 scripts/release/promote.py status

[doc('Follow one workflow run to the end')]
[group('release')]
release-watch run_id:
    python3 scripts/release/promote.py watch "{{run_id}}"

# ==============================================================================
# 🔧 Setup
# ==============================================================================

[doc('Install tools and synchronize the Python project')]
[group('setup')]
setup: setup-hooks
    mise install
    uv sync --project scripts/src --group docs --locked

[doc('Point Git at the checked-in hooks of this worktree')]
[group('setup')]
setup-hooks:
    #!/bin/bash
    set -euo pipefail
    bash scripts/hooks/install-hooks.sh

[group('tooling')]
sgate *ARGS:
    uv run --project scripts/src --group docs sgate {{ARGS}}

# The ADR command line. Gradle builds the distribution and owns its freshness —
# the recipe never decides on its own whether the binary is stale, because a
# hand-maintained input list is a second opinion about Gradle's task inputs, and
# a wrong one is worse than none.
[doc('Build the ADR CLI with Gradle and run it (e.g. `just adr list`)')]
[group('tooling')]
adr *ARGS:
    #!/usr/bin/env bash
    set -euo pipefail
    ./gw :adr-cli:installDist >&2
    exec adr-cli/build/install/singularity-adr/bin/singularity-adr "$@"

[group('tooling')]
maestro *ARGS:
    uv run --project scripts/src run-maestro {{ARGS}}

[group('tooling')]
emulator *ARGS:
    uv run --project scripts/src ensure-emulator {{ARGS}}

[group('tooling')]
trace *ARGS:
    uv run --project scripts/src python -m traceability {{ARGS}}
