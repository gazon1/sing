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

[doc('Install git hooks (pre-commit, pre-push, post-checkout, post-merge)')]
[group('setup')]
setup-hooks:
    #!/bin/bash
    set -euo pipefail

    # Hooks are version-controlled in .githooks/ and installed as Git config
    # hooks in THIS worktree's own config.worktree (extensions.worktreeConfig).
    # This keeps installation worktree-scoped and repo-local: no shared absolute
    # core.hooksPath, no global git config, no hook directory shared across
    # worktrees through a single config value.
    #
    # The hooks still run through the repository's hk/pre-push machinery:
    # pre-commit/post-checkout/post-merge invoke hk or the task scripts they
    # delegate to; pre-push remains the specialized .githooks/pre-push.
    ROOT="$(git rev-parse --show-toplevel)"
    GITDIR="$(git rev-parse --git-dir)"
    COMMONDIR="$(git -C "$ROOT" rev-parse --git-common-dir)"
    if [[ "$COMMONDIR" != /* ]]; then
        COMMONDIR="$(cd "$ROOT/$COMMONDIR" && pwd)"
    fi

    # The hooks live in this checkout. Install commands that execute this
    # checkout's own .githooks scripts; never point a worktree at another
    # checkout's hook directory.
    for required in pre-commit pre-push post-checkout post-merge; do
        if [[ ! -x "$ROOT/.githooks/$required" ]]; then
            echo "ERROR: $ROOT/.githooks/$required is missing or not executable." >&2
            echo "Refusing to install hooks: this worktree must carry its own hook scripts." >&2
            exit 1
        fi
    done
    HOOKS_DIR="$ROOT/.githooks"

    git_version_raw="$(git --version | grep -oE '[0-9]+\.[0-9]+(\.[0-9]+)?' | head -1)"
    git_major="${git_version_raw%%.*}"
    git_minor_patch="${git_version_raw#*.}"
    git_minor="${git_minor_patch%%.*}"
    if [[ "$git_major" -lt 2 || ( "$git_major" -eq 2 && "$git_minor" -lt 54 ) ]]; then
        echo "ERROR: git $git_version_raw does not support config-based hooks (hook.<name>.command/event, needs Git >= 2.54)." >&2
        echo "Refusing to install hooks: upgrade git to >= 2.54, then rerun \`just setup-hooks\`." >&2
        exit 1
    fi

    echo "=== Installing worktree-scoped git hooks ==="

    # Worktree-local config file. --file writes exactly this file.
    WT_CONFIG="$GITDIR/config.worktree"

    # Enabling extensions.worktreeConfig makes git read core.bare from every
    # worktree's config.worktree. Repair all existing linked worktrees first
    # while the extension may still be off, so no worktree becomes unusable.
    shared_bare="$(git config --file "$COMMONDIR/config" --get core.bare 2>/dev/null || true)"
    is_bare_main_entry=false
    if [[ "$GITDIR" == "$COMMONDIR" && "$shared_bare" == "true" ]]; then
        is_bare_main_entry=true
    fi
    if [[ "$is_bare_main_entry" != "true" ]]; then
        git config --file "$WT_CONFIG" core.bare false
    fi
    for linked_git_dir in "$COMMONDIR"/worktrees/*/; do
        [[ -d "$linked_git_dir" ]] || continue
        git config --file "$linked_git_dir/config.worktree" core.bare false
    done

    # The per-worktree config is only visible when extensions.worktreeConfig is
    # true. Enable it after all worktrees have core.bare=false.
    git config extensions.worktreeConfig true

    # Remove obsolete core.hooksPath from worktree config; the shared value, if
    # any, is handled separately below after we know hooks are installed.
    git config --file "$WT_CONFIG" --unset-all core.hooksPath 2>/dev/null || true

    install_hook() {
        local event="$1" name="$2" command="$3"
        git config --file "$WT_CONFIG" "hook.$name.command" "$command"
        git config --file "$WT_CONFIG" "hook.$name.event" "$event"
    }

    # Hook commands run from the worktree root. Paths are relative to it.
    install_hook pre-commit  hk-pre-commit  'bash .githooks/pre-commit'
    install_hook post-checkout hk-post-checkout 'bash .githooks/post-checkout'
    install_hook post-merge  hk-post-merge  'bash .githooks/post-merge'
    install_hook pre-push    hk-pre-push    'bash .githooks/pre-push'

    # Remove obsolete core.hooksPath from the shared config if it points at the
    # old .githooks layout. A user-set hooksPath elsewhere is left alone.
    SHARED_HOOKS_PATH="$(git config --local --get core.hooksPath 2>/dev/null || true)"
    case "$SHARED_HOOKS_PATH" in
        .githooks|"$HOOKS_DIR")
            git config --local --unset-all core.hooksPath 2>/dev/null || true
            echo "removed obsolete shared core.hooksPath ($SHARED_HOOKS_PATH)"
            ;;
    esac

    echo "hooks installed in $WT_CONFIG"
    git config --file "$WT_CONFIG" --get-regexp '^hook\.hk-.*\.event$' | sed 's/^/  /'

    # SSH keepalive is separate from hook installation: it prevents a long
    # pre-push from losing its SSH connection, but it is not a hook. It belongs
    # in the shared config so all worktrees benefit. Do not overwrite a custom
    # core.sshCommand — it may carry a port, identity, or proxy.
    if [[ -z "$(git config --local --get core.sshCommand || true)" ]]; then
        git config --local core.sshCommand \
            "ssh -o ServerAliveInterval=30 -o ServerAliveCountMax=10"
        echo "core.sshCommand -> ssh keepalive (shared config)"
    else
        echo "core.sshCommand already configured -> left alone"
    fi
