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
    #
    # The checkout root is the directory the JUSTFILE lives in — and NOT the
    # output of `git rev-parse --show-toplevel`: a checkout whose shared
    # config was corrupted to `core.bare = true` refuses that command, and
    # this recipe is one of the ways such a checkout is repaired. `just` runs
    # a recipe in the justfile's own directory, so `justfile_directory()`
    # answers the question without asking git anything.
    ROOT="$(justfile_directory)"
    cd "$ROOT"

    # The layout comes from config/git-layout.sh — the same helper
    # scripts/doctor.sh and scripts/setup-worktree.sh read, so the three
    # cannot drift apart. The facts it holds are the ones a migration needs:
    # where THIS worktree's own config file is, where the common dir is,
    # where the primary worktree's root is, and which core.hooksPath values
    # the old installation wrote.
    if [[ ! -f "$ROOT/config/git-layout.sh" ]]; then
        echo "ERROR: $ROOT/config/git-layout.sh is missing." >&2
        exit 1
    fi
    # shellcheck source=config/git-layout.sh
    . "$ROOT/config/git-layout.sh"
    GITDIR="$GIT_LAYOUT_GIT_DIR"
    COMMONDIR="$GIT_LAYOUT_COMMON_DIR"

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
    WT_CONFIG="$GIT_LAYOUT_WORKTREE_CONFIG"

    # Enabling extensions.worktreeConfig makes git read core.bare from every
    # worktree's config.worktree. Repair all existing linked worktrees first
    # while the extension may still be off, so no worktree becomes unusable.
    is_bare_main_entry=false
    if [[ "$GITDIR" == "$COMMONDIR" && "$GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE" != "true" ]]; then
        is_bare_main_entry=true
    fi

    # The preparation is FAIL-CLOSED: a worktree whose config file refuses the
    # write stays broken, and switching the extension on anyway turns it into
    # a bare repository. So every write is checked, and the worktree that
    # failed is named before the switch is touched.
    prepare_worktree_config() {
        local config_file="$1"
        if ! git config --file "$config_file" core.bare false; then
            echo "ERROR: could not write core.bare=false into $config_file — refusing to switch extensions.worktreeConfig on with an unprepared worktree." >&2
            exit 1
        fi
    }

    if [[ "$is_bare_main_entry" != "true" ]]; then
        prepare_worktree_config "$WT_CONFIG"
    fi
    for linked_git_dir in "$COMMONDIR"/worktrees/*; do
        [[ -d "$linked_git_dir" ]] || continue
        prepare_worktree_config "$linked_git_dir/config.worktree"
    done
    # The PRIMARY worktree — the work tree the repository was cloned into. Its
    # own config file is the common dir's config.worktree, which the loop above
    # does not cover: a migration that runs from a linked worktree leaves the
    # primary reading the shared core.bare, and the primary breaks the moment
    # the extension is switched on.
    #
    # It is prepared only when the main entry is an ordinary checkout — the
    # FACT decides it (GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE), not the root: a
    # checkout with a separate git dir has no root to report while its main
    # entry is a work tree all the same. In the bare repository's own main
    # entry that same file would un-bare the repository for every worktree at
    # once.
    if [[ "$GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE" == "true" \
        && "$WT_CONFIG" != "$COMMONDIR/config.worktree" ]]; then
        prepare_worktree_config "$COMMONDIR/config.worktree"
    fi

    # ── The order the three implementations share ────────────────────────────
    #
    # Every worktree's bare flag first (above), then the obsolete hooks paths,
    # then the hook entries, and the SWITCH goes on LAST — the same order
    # scripts/setup-worktree.sh and `scripts/doctor.sh --fix` use.
    #
    # The order is the fail-closed one: a checkout that has BOTH the old hooks
    # path and the new entries runs its hooks TWICE — the configured hook
    # first, the hook in the hooks directory last (git-hook(1), git 2.54+;
    # measured on git 2.56). So the paths go before the entries, and the
    # entries go before the switch.
    #
    # The paths go first even when the extension is ALREADY on: while the
    # extension is off, an entry written into the per-worktree config is
    # INERT — but with the extension on, the very same entry is LIVE, and a
    # live entry next to the old hooks path runs the hook twice. So the
    # entries are written only after the paths are gone, in every case.

    # The hook entries are made REVERSIBLE first — before anything is taken
    # away — so that a recipe that fails afterwards can put them back. A file
    # that cannot be read stops the recipe here, while there is still nothing
    # to put back.
    if ! git_layout_snapshot_managed_hooks "$WT_CONFIG"; then
        echo "ERROR: could not read the hook entries in $WT_CONFIG." >&2
        echo "Nothing was taken away, and the hooks that ran before still run — fix the file and run this again." >&2
        exit 1
    fi

    # Remove obsolete core.hooksPath from worktree config; the shared value, if
    # any, is handled separately below.
    #
    # The removal is CHECKED: a config file that refuses the write leaves the
    # old hooks path in place, and the migration would report success over a
    # checkout that keeps running another checkout's hooks. A removal that did
    # not happen stops the recipe BEFORE the entries are written: the old path
    # is then still in place, the old hooks keep running, and no entry is
    # written next to it.
    #
    # The removed value is kept: a write that cannot be finished has to PUT IT
    # BACK, so the checkout keeps running the hooks it ran before.
    LOCAL_HOOKS_PATH="$(git config --file "$WT_CONFIG" --get core.hooksPath 2>/dev/null || true)"
    if ! git_layout_unset_config_key "$WT_CONFIG" core.hooksPath; then
        echo "ERROR: could not remove core.hooksPath from $WT_CONFIG." >&2
        echo "The old hooks path is still in place and still runs the hooks — no hook entry is written next to it, and the switch stays off; fix the file and run this again." >&2
        exit 1
    fi

    # Remove the obsolete core.hooksPath from the shared config.
    #
    # The old installation wrote an ABSOLUTE core.hooksPath into the shared
    # config: the canonical checkout's .githooks (or its .git/hooks), resolved
    # to a real path. A migration that only knows its own checkout does not
    # recognise that value, and it survives the migration — and the gate
    # rejects EVERY absolute shared hooksPath.
    #
    # So an absolute shared hooksPath is removed whatever it points at: it is a
    # defect in this model (the hooks live in the worktree's own config), and
    # the gate this recipe serves says the same. A relative value that is not
    # the obsolete .githooks is left alone.
    SHARED_HOOKS_PATH="$(git config --file "$GIT_LAYOUT_SHARED_CONFIG" --get core.hooksPath 2>/dev/null || true)"
    SHARED_HOOKS_PATH_REMOVED=""
    if [[ -n "$SHARED_HOOKS_PATH" ]]; then
        remove_shared_hooks_path=false
        legacy_shared_hooks_path=false
        if [[ "$SHARED_HOOKS_PATH" == /* ]]; then
            remove_shared_hooks_path=true
            resolved_shared="$(readlink -f "$SHARED_HOOKS_PATH" 2>/dev/null || printf '%s' "$SHARED_HOOKS_PATH")"
            for legacy_path in "${GIT_LAYOUT_LEGACY_HOOKS_PATHS[@]}"; do
                [[ "$legacy_path" == /* ]] || continue
                resolved_legacy="$(readlink -f "$legacy_path" 2>/dev/null || printf '%s' "$legacy_path")"
                if [[ "$resolved_shared" == "$resolved_legacy" ]]; then
                    legacy_shared_hooks_path=true
                    break
                fi
            done
        else
            for legacy_path in "${GIT_LAYOUT_LEGACY_HOOKS_PATHS[@]}"; do
                [[ "$legacy_path" == /* ]] && continue
                if [[ "$SHARED_HOOKS_PATH" == "$legacy_path" ]]; then
                    remove_shared_hooks_path=true
                    legacy_shared_hooks_path=true
                    break
                fi
            done
        fi
        if [[ "$remove_shared_hooks_path" == "true" ]]; then
            # The removal is CHECKED: a shared config that refuses the write
            # leaves the old absolute hooksPath exactly where it was, and every
            # worktree of the repository keeps running it while the recipe
            # reports success. The file that refused the write is named, and
            # the recipe stops BEFORE the entries are written.
            if ! git_layout_unset_config_key "$GIT_LAYOUT_SHARED_CONFIG" core.hooksPath; then
                echo "ERROR: could not remove core.hooksPath from $GIT_LAYOUT_SHARED_CONFIG." >&2
                echo "The old hooks path is still in place — no hook entry is written next to it, and the switch stays off; fix the file and run this again." >&2
                if git_layout_rollback_hooks_paths "$WT_CONFIG" "$LOCAL_HOOKS_PATH" "$GIT_LAYOUT_SHARED_CONFIG" ""; then
                    echo "The hooks path of this worktree was put back." >&2
                else
                    echo "AND the hooks path of this worktree could not be put back." >&2
                fi
                exit 1
            fi
            SHARED_HOOKS_PATH_REMOVED="$SHARED_HOOKS_PATH"
            if [[ "$legacy_shared_hooks_path" == "true" ]]; then
                echo "removed obsolete shared core.hooksPath ($SHARED_HOOKS_PATH)"
            else
                echo "removed the shared core.hooksPath ($SHARED_HOOKS_PATH) — a shared hooks path is a defect in this model; restore it if it was yours"
            fi
        fi
    fi

    # ── The hook entries — after the obsolete hooks paths ──────────────────
    #
    # The entries come after the paths on purpose: an entry that is live next
    # to the old hooks path runs the hook twice, and the entries are live
    # whenever the extension is ALREADY on.
    #
    # The writes are CHECKED, and the entries were made reversible above —
    # before anything was taken away — so an entry that was not there before
    # has to go away again if the recipe fails, and one that was there has to
    # come back with the values it had.
    install_hook() {
        local event="$1" name="$2" command="$3"
        git config --file "$WT_CONFIG" "hook.$name.command" "$command" || return 1
        git config --file "$WT_CONFIG" "hook.$name.event" "$event" || return 1
    }

    # Hook commands run from the worktree root. Paths are relative to it.
    HOOK_WRITE_FAILED=""
    if ! install_hook pre-commit  hk-pre-commit  'bash .githooks/pre-commit'; then
        HOOK_WRITE_FAILED=hk-pre-commit
    elif ! install_hook post-checkout hk-post-checkout 'bash .githooks/post-checkout'; then
        HOOK_WRITE_FAILED=hk-post-checkout
    elif ! install_hook post-merge  hk-post-merge 'bash .githooks/post-merge'; then
        HOOK_WRITE_FAILED=hk-post-merge
    elif ! install_hook pre-push  hk-pre-push  'bash .githooks/pre-push'; then
        HOOK_WRITE_FAILED=hk-pre-push
    fi
    if [[ -n "$HOOK_WRITE_FAILED" ]]; then
        echo "ERROR: could not write the hook entry $HOOK_WRITE_FAILED into $WT_CONFIG." >&2
        echo "This worktree's hooks are not installed — fix the file and run this again." >&2
        ROLLBACK_RC=0
        git_layout_rollback_migration \
            "$WT_CONFIG" "$WT_CONFIG" "$LOCAL_HOOKS_PATH" \
            "$GIT_LAYOUT_SHARED_CONFIG" "$SHARED_HOOKS_PATH_REMOVED" || ROLLBACK_RC=$?
        if [[ "$ROLLBACK_RC" == "0" ]]; then
            echo "The hook entries and the hooks paths were put back, so the hooks that ran before still run." >&2
        elif [[ "$ROLLBACK_RC" == "1" ]]; then
            echo "The hook entries were put back, but the hooks paths could not be: this checkout runs no hooks until the recipe succeeds." >&2
        else
            echo "AND the hook entries could not be put back: the hooks paths stay away on purpose, because a checkout that has both the old hooks path and the entries the recipe wrote runs its hooks twice; this checkout runs no hooks until the recipe succeeds." >&2
        fi
        exit 1
    fi

    # The per-worktree config is only visible when extensions.worktreeConfig is
    # true. Enable it after all worktrees have core.bare=false, after the
    # obsolete hooks paths are gone, and after this worktree's own hooks are in
    # place — the switch is the LAST write.
    #
    # A switch that cannot be written is a repair that did not happen: the
    # hook entries written above stay inert, so the refusal names the file
    # that refused the write instead of letting the recipe report success.
    # And the hooks paths that were taken away are PUT BACK, so the checkout
    # keeps running the hooks it ran before. The entries stay where they are:
    # they are COMPLETE, and with the extension still off they are inert.
    #
    # The switch is read the way Git reads it: "yes", "on" and "1" are the
    # boolean true, so a repository that already has it on is not written to
    # again. The read happens in the layout helper, which refuses a value Git
    # cannot read — so the value this recipe acts on is one Git accepts.
    if [[ "$GIT_LAYOUT_WORKTREE_CONFIG_SWITCH" != "true" ]]; then
        # git-config-shared: the extension is a repo-wide switch — it belongs in the
        # shared config of the whole repository, and the ADR that describes it says
        # so: docs/decisions/2026-11-30-worktree-scoped-git-config-hooks.md
        if ! git config extensions.worktreeConfig true; then
            echo "ERROR: extensions.worktreeConfig could not be written into $GIT_LAYOUT_SHARED_CONFIG." >&2
            echo "The hooks stay inert until the switch is on — fix the file and run this again." >&2
            if git_layout_rollback_hooks_paths \
                "$WT_CONFIG" "$LOCAL_HOOKS_PATH" \
                "$GIT_LAYOUT_SHARED_CONFIG" "$SHARED_HOOKS_PATH_REMOVED"; then
                echo "The hooks paths were put back, so the hooks that ran before still run." >&2
            else
                echo "AND the hooks paths could not be put back: this checkout runs no hooks until the recipe succeeds." >&2
            fi
            exit 1
        fi
    fi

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
