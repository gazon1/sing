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

# ==============================================================================
# 🔧 Setup
# ==============================================================================

[doc('Install tools and synchronize the Python project')]
[group('setup')]
setup: setup-hooks
    mise install
    uv sync --project scripts/src --group docs --locked

[doc('Point Git at the checked-in hooks')]
[group('setup')]
setup-hooks:
    #!/bin/bash
    set -euo pipefail

    # A relative hooks path is resolved against each worktree root. Every
    # worktree carries the same tracked .githooks directory, so one shared
    # setting is correct everywhere.
    if [[ ! -x .githooks/pre-commit || ! -x .githooks/pre-push ]]; then
        echo "ERROR: .githooks/pre-commit and .githooks/pre-push must be executable." >&2
        exit 1
    fi
    git config core.hooksPath .githooks
    echo "core.hooksPath -> .githooks"

    # A long pre-push holds git's SSH connection to the remote open and idle.
    # Git opens the connection BEFORE the hook runs, and the detekt verdict in
    # the hook takes minutes — so the connection sits there with nothing on it,
    # GitHub closes it, and the push fails with 141 *after* the hook printed its
    # own verdict and said the tree was clean.
    #
    # The keepalive belongs to the SHARED config, not to a worktree: it is
    # harmless everywhere, and the per-worktree copy had to be applied by hand
    # in every worktree — so a fresh worktree or the canonical checkout could
    # still lose the connection. This recipe already writes the shared config
    # (core.hooksPath above), so the keepalive is written next to it.
    #
    # Only set it when the shared config has no core.sshCommand: a configured
    # value may carry a different binary, a port or an identity, and
    # overwriting it would break the push in a way nobody would read as this.
    # --local is the SHARED config file (the worktree file is --worktree).
    if [[ -z "$(git config --local --get core.sshCommand || true)" ]]; then
        git config --local core.sshCommand \
            "ssh -o ServerAliveInterval=30 -o ServerAliveCountMax=10"
        echo "core.sshCommand -> ssh with a keepalive (a long pre-push must not outlive the connection)"
    else
        echo "core.sshCommand already configured -> left alone (it may carry a binary, port or identity)"
    fi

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
