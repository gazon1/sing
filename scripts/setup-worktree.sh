#!/usr/bin/env bash
#
# Make a worktree use its OWN hooks, and prepare its private Gradle home.
#
# Run once per worktree, right after creating it:
#
#     git worktree add ../my-worktree -b my-branch
#     ./scripts/setup-worktree.sh
#
# Why the second step is manual
#
# Hooks are installed as Git config hooks in THIS worktree's own
# `config.worktree` (hook.<name>.command/event). That keeps installation
# worktree-scoped and repo-local: no shared absolute core.hooksPath, no global
# git config, no hook directory shared across worktrees through one config
# value. The old core.hooksPath model was wrong for worktrees because a shared
# config value made every worktree run hooks from one checkout.
#
# Git resolves hook configuration before any hook runs, so a hook cannot
# install itself. The value is therefore written per worktree, through the
# worktree-scoped config Git provides for exactly this.
#
# The bare flag — the other half of the same switch
#
# `extensions.worktreeConfig` is repo-wide, and it is the switch that makes the
# per-worktree config visible at all. Once it is on, Git reads `core.bare` from
# the per-worktree config, and a worktree whose per-worktree config does not say
# `core.bare = false` is taken for a bare repository: every command that needs a
# work tree dies with "fatal: this operation must be run in a work tree" —
# `git status`, `git add`, `git commit`, `git rebase`, all of them.
#
# `git worktree add` does NOT write that line. Measured on git 2.56: the
# command copies the MAIN worktree's `config.worktree` into the new worktree's
# — and the main worktree of a bare repository has no such file, so a new
# worktree gets nothing and is born broken. A worktree created before the
# switch never gets the line either. Every worktree needs the repair, and a
# worktree created afterwards needs it just as much.
#
# Therefore the order here is not cosmetic:
#
#   1. every worktree's per-worktree config gets `core.bare = false` FIRST,
#      while the extension is still off and those files are inert;
#   2. the obsolete hooks paths are removed — this worktree's own and the
#      shared one — because a checkout that has BOTH the old hooks path and
#      the new hook entries runs its hooks TWICE (git runs the configured hook
#      first and the hook in the hooks directory last);
#   3. this worktree's per-worktree config gets its hook commands — only
#      AFTER the paths are gone, so that the entries are never active next to
#      the old hooks path, not even when the extension is ALREADY on;
#   4. the extension is switched on LAST — and a write that fails puts the
#      removed paths back, so the checkout is never left without hooks.
#
# The per-worktree config is written with `git config --file <path>`, never
# with `git config --worktree`. The two commands do not write to the same
# place, and the destination depends on the command:
#
#   - `git config --worktree` resolves its target through Git. In a linked
#     worktree it lands in that worktree's own `config.worktree`; in the MAIN
#     entry of a bare repository it lands in the main entry's `config.worktree`,
#     where a `core.bare = false` un-bares the repository — `git rev-parse
#     --is-bare-repository` answers `false` there. Without the extension it
#     lands in the shared config, or is refused outright when the repository
#     has more than one working tree.
#   - plain `git config` always lands in the SHARED config, from any worktree
#     — including a worktree Git already considers bare. That is how a
#     `core.bare = false` reached the shared config of a bare repository and
#     un-bared it for every worktree at once.
#
# `--file` writes exactly the file it is given: no repository is resolved, the
# destination is this script's decision rather than Git's, and a file that must
# not be written cannot be written by accident.
#
# Idempotent: safe to re-run. Never starts Gradle.
#
# It DOES touch the network, once: the Python environment is installed with uv
# (the same installer CI uses), and uv resolves packages. Everything else here
# is local. Pass SINGULARITY_TOOLS_VENV to choose where the venv goes.

#
# See docs/decisions/2026-10-04-gradle-daemon-isolation.md
# See docs/decisions/2026-10-23-the-bare-flag-lives-in-the-worktree-config.md
#
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

die() {
    echo "ERROR: $*" >&2
    exit 1
}

# ── Where this worktree's config lives ──────────────────────────────────────
#
# The layout is resolved by config/git-layout.sh — the same helper
# scripts/doctor.sh uses, so the two cannot drift apart. It resolves WITHOUT
# Git, on purpose: the worktree this script repairs may be one that Git
# already considers bare, and a bare worktree answers no questions.
#
# The helper also refuses what it does not understand — loudly, with a
# message on stderr — instead of guessing: a linked worktree's `.git` is a
# FILE that names its git dir, the main worktree's `.git` is that git dir
# itself, and the common dir is named by the `commondir` file inside a linked
# worktree's git dir.
#
# The helper normally sits in the checkout this script lives in
# (config/git-layout.sh). GIT_LAYOUT_HELPER names it when the checkout does
# not carry it — a checkout whose `config` is a FILE (the bare repository's
# own main entry), for instance.
helper="${GIT_LAYOUT_HELPER:-$root/config/git-layout.sh}"
if [[ ! -f "$helper" ]]; then
    die "the layout helper is missing: $helper"
fi
# shellcheck source=../config/git-layout.sh
. "$helper"

# The helper resolves the checkout that CONTAINS the current directory, and
# this script is about ITS OWN checkout — the one the script lives in. A
# checkout found further up is another repository, and repairing that one
# would be a repair nobody asked for.
if [[ "$GIT_LAYOUT_ROOT" != "$root" ]]; then
    die "no .git here — run this inside a git worktree"
fi

git_dir="$GIT_LAYOUT_GIT_DIR"
common_dir="$GIT_LAYOUT_COMMON_DIR"
shared_config="$GIT_LAYOUT_SHARED_CONFIG"
worktree_config="$GIT_LAYOUT_WORKTREE_CONFIG"

# A shared `core.worktree` makes every worktree of this repository resolve its
# files somewhere else — and it fails silently: `git status` reports files that
# are present on disk as deleted, and a commit can record a tree that is not
# the one in front of the author. It gets there when something writes the
# config without `--worktree` while the extension was off, which is why the
# extension is switched on at the end of this script and why the value is
# checked here.
#
# The value belongs to the worktree it names, and a worktree names itself.
shared_worktree="$(git config --file "$shared_config" --get core.worktree || true)"
if [[ -n "$shared_worktree" && "$shared_worktree" != "$root" ]]; then
    # git-config-shared: the value lives IN the shared config, and the shared
    # config is where it does the damage — every worktree of this repository
    # reads it. Naming the file says so out loud; a plain `git config --unset`
    # would write wherever Git resolved the read, which is not the same place.
    git config --file "$shared_config" --unset core.worktree
    echo "removed a shared core.worktree that pointed at $shared_worktree"
    echo "  (it made every other worktree of this repository read someone else's files)"
fi

# ── Write the per-worktree config by file ───────────────────────────────────
#
# `git config --file` touches exactly the file it is given: no repo is resolved,
# no shared config is reachable, and a worktree that Git considers bare cannot
# redirect the write somewhere else.
set_value() {  # <file> <key> <value>
    mkdir -p "$(dirname "$1")"
    git config --file "$1" "$2" "$3"
}

# The PREPARATION of a worktree's bare flag is fail-closed: a worktree whose
# config file refuses the write stays broken, and switching the extension on
# anyway would turn it into a bare repository. So every write is checked, and
# the worktree that failed is named before the script gives up.
prepare_worktree_config() {  # <config file>
    local config_file="$1"
    if ! git config --file "$config_file" core.bare false; then
        die "could not write core.bare=false into $config_file — refusing to switch extensions.worktreeConfig on with an unprepared worktree"
    fi
}

shared_bare_before="$(git config --file "$shared_config" --get core.bare || true)"

# Is this the BARE REPOSITORY ITSELF rather than one of its worktrees?
#
# The two look alike from the outside: in both, the git dir equals the common
# dir, and the shared config can say the same thing. They differ in the SHAPE
# of the tree: the main entry of a bare repository that stands on its own has
# no directory whose own `.git` entry names the common dir, while a checkout
# has one. The INDEX is not the difference — a bare repository can have one
# (a `git add` run against it with a work tree points at writes the index
# into it), and a checkout that was initialized and never staged anything has
# none.
#
# That is the difference between "this is a bare repository, leave its flag
# alone" and "this is a checkout whose core.bare was corrupted, and it is
# repairable": the second one is repaired, the first one is not.
#
# It matters, because a `core.bare = false` written in the main entry's
# per-worktree config turns the bare repository into a non-bare one — and
# nothing else in the tree would notice. The bare repository's main entry is
# not a worktree, so it is not repaired here: it is left as it is. The helper
# resolved which of the two this is, by the shape of the tree and by the
# repository's own record of how it was created (core.logallrefupdates).
is_bare_main_entry=false
if [[ "$git_dir" == "$common_dir" && "$GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE" != "true" ]]; then
    is_bare_main_entry=true
fi

install_hook() {  # <file> <event> <name> <command>
    set_value "$1" "hook.$3.command" "$4" || return 1
    set_value "$1" "hook.$3.event" "$2" || return 1
}

# ── Phase 1: prepare every worktree's bare flag ─────────────────────────────
#
# This worktree: the bare flag first (a bare worktree cannot run Git at all),
# then its own hook commands.
if [[ "$is_bare_main_entry" == "true" ]]; then
    echo "this is the bare repository itself, not a worktree of it — its bare flag is left alone"
else
    prepare_worktree_config "$worktree_config"
fi

# Every OTHER worktree of the repository needs the bare flag too, and it needs
# it before the extension is switched on: a worktree that Git considers bare
# cannot run `git config --worktree` either, so it cannot be asked to fix
# itself after the fact. The main worktree is left alone on purpose — Git
# reports it as `bare` in that case, and a `core.bare = false` written there
# would turn the bare repository itself into a non-bare one.
#
# The PREPARATION is fail-closed: a worktree whose config file refuses the
# write stays broken, and switching the extension on anyway would turn it
# into a bare repository. So every write is checked, and the worktree that
# failed is named before the script gives up.
for linked_git_dir in "$common_dir"/worktrees/*; do
    [[ -d "$linked_git_dir" ]] || continue
    prepare_worktree_config "$linked_git_dir/config.worktree"
done

# The PRIMARY worktree — the work tree the repository was cloned into. Its own
# config file is the common dir's `config.worktree`, which the linked-worktree
# loop above does not cover: a migration that runs from a linked worktree
# leaves the primary reading the shared `core.bare`, and the primary breaks
# the moment the extension is switched on.
#
# It is prepared only when the main entry is an ordinary checkout — the FACT
# decides it (GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE), not the root: a checkout
# with a separate git dir has no root to report while its main entry is a
# work tree all the same. The bare repository's own main entry is left alone:
# the file would un-bare the repository for every worktree at once.
if [[ "$GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE" == "true" \
    && "$worktree_config" != "$common_dir/config.worktree" ]]; then
    prepare_worktree_config "$common_dir/config.worktree"
fi

git_version_raw="$(git --version | grep -oE '[0-9]+\.[0-9]+(\.[0-9]+)?' | head -1)"
git_major="${git_version_raw%%.*}"
git_minor_patch="${git_version_raw#*.}"
git_minor="${git_minor_patch%%.*}"
if [[ "$git_major" -lt 2 || ( "$git_major" -eq 2 && "$git_minor" -lt 54 ) ]]; then
    die "git $git_version_raw does not support config-based hooks (hook.<name>.command/event, needs Git >= 2.54); upgrade git, then rerun scripts/setup-worktree.sh"
fi

for required in pre-commit pre-push post-checkout post-merge; do
    if [[ ! -x "$root/.githooks/$required" ]]; then
        die "$root/.githooks/$required is missing or not executable; refusing to install incomplete hook configuration"
    fi
done


# ── Phase 2: the obsolete hooks paths — before the hook entries ─────────────
#
# The hook entries are made REVERSIBLE first — before anything is taken away
# — so that a migration that fails afterwards can put them back. A file that
# cannot be read stops the migration here, while there is still nothing to
# put back.
if ! git_layout_snapshot_managed_hooks "$worktree_config"; then
    die "could not read the hook entries in $worktree_config — nothing was taken away, and the hooks that ran before still run; fix the file and run this again"
fi
#
# The hooks path is what runs the hooks UNTIL the switch is on: until then the
# per-worktree config is INERT, and Git runs the hook in the hooks directory.
# And while BOTH are in place, Git runs the hook TWICE — the configured hook
# first, the hook in the hooks directory last (git-hook(1), git 2.54+;
# measured on git 2.56).
#
# So the hooks paths go BEFORE the hook entries, and the entries go before the
# switch — which is the LAST write.
#
# The paths go first even when the extension is ALREADY on. That is the case
# the order used to get wrong: with the switch on, the per-worktree config is
# not inert, so an entry written into it is LIVE — and an entry that is live
# next to the old hooks path runs the hook a second time. So the entries are
# written only after the paths are gone, in every case.
#
# Both removals are CHECKED, and a removal that did not happen stops the
# migration BEFORE the entries are written: the old path is then still in
# place, the old hooks keep running, and no entry is written next to it.
#
# The removed values are kept, because a switch that cannot be written has to
# PUT THEM BACK: a checkout whose old hooks are gone and whose new hooks are
# invisible runs NO hooks at all.
#
# The order of the two removals is the safe one: this worktree's own value
# first, the shared one second. While the switch is off, this worktree's own
# file is INERT — the shared value is the one that runs the hooks — so a
# removal that fails leaves the hooks running either way.
local_hooks_path="$(git config --file "$worktree_config" --get core.hooksPath 2>/dev/null || true)"
if ! git_layout_unset_config_key "$worktree_config" core.hooksPath; then
    die "could not remove core.hooksPath from $worktree_config — the old hooks path is still in place and still runs the hooks; no hook entry is written next to it, and the switch stays off; fix the file and run this again"
fi

# The obsolete shared hooks path.
#
# The old installation wrote an ABSOLUTE `core.hooksPath` into the shared
# config: the canonical checkout's `.githooks` (or its `.git/hooks`), resolved
# to a real path. A migration that only knows its own checkout does not
# recognise that value, and it survives the migration — and the gate rejects
# EVERY absolute shared hooksPath. So the value is compared the way the old
# installation wrote it: resolved.
#
# An absolute shared hooksPath is removed whatever it points at: it is a
# defect in this model (the hooks live in the worktree's own config), and the
# gate the migration serves says the same.
shared_hooks_path="$(git config --file "$shared_config" --get core.hooksPath 2>/dev/null || true)"
shared_hooks_path_removed=""
if [[ -n "$shared_hooks_path" ]]; then
    obsolete_shared_hooks_path=false
    legacy_shared_hooks_path=false
    if [[ "$shared_hooks_path" == /* ]]; then
        obsolete_shared_hooks_path=true
        resolved_shared="$(readlink -f "$shared_hooks_path" 2>/dev/null || printf '%s' "$shared_hooks_path")"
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
            if [[ "$shared_hooks_path" == "$legacy_path" ]]; then
                obsolete_shared_hooks_path=true
                legacy_shared_hooks_path=true
                break
            fi
        done
    fi
    if [[ "$obsolete_shared_hooks_path" == "true" ]]; then
        # The removal is CHECKED: a shared config that refuses the write
        # leaves the old absolute hooksPath exactly where it was, and every
        # worktree of the repository keeps running another checkout's hooks
        # while the migration reports success. So the file that refused the
        # write is named, and the migration fails BEFORE the switch goes on.
        if ! git_layout_unset_config_key "$shared_config" core.hooksPath; then
            # The migration takes things away only when it can finish: a
            # failure after a removal puts the removed path back, so the
            # checkout is left the way it was found.
            if git_layout_rollback_hooks_paths "$worktree_config" "$local_hooks_path" "$shared_config" ""; then
                die "could not remove core.hooksPath from $shared_config — the old hooks path is still in place and every worktree would keep running it; the hooks path of this worktree was put back; no hook entry is written next to it; fix the file and run this again"
            fi
            die "could not remove core.hooksPath from $shared_config — the old hooks path is still in place and every worktree would keep running it, AND the hooks path of this worktree could not be put back; no hook entry is written next to it; fix the file and run this again"
        fi
        shared_hooks_path_removed="$shared_hooks_path"
        if [[ "$legacy_shared_hooks_path" == "true" ]]; then
            echo "removed obsolete shared core.hooksPath ($shared_hooks_path)"
        else
            echo "removed the shared core.hooksPath ($shared_hooks_path) — a shared hooks path is a defect in this model; restore it if it was yours"
        fi
    fi
fi

# ── Phase 3: the hook entries — after the obsolete hooks paths ───────────
#
# Install hooks in THIS worktree's config. This does not touch other worktrees.
#
# The order the three implementations share: every worktree's bare flag first
# (phase 1), then the obsolete hooks paths (phase 2), then the hook entries
# (phase 3), and the SWITCH goes on LAST.
#
# The entries come after the paths on purpose. While the extension is off the
# per-worktree config is INERT, so an entry written there is not the one Git
# runs — but when the extension is ALREADY on, the very same entry is LIVE.
# An entry that is live next to the old hooks path runs the hook TWICE, so the
# entries are written only once the paths are gone.
#
# The writes are CHECKED, and the entries were made reversible in phase 2 —
# before anything was taken away — so an entry that was not there before has
# to go away again if the migration fails, and one that was there has to come
# back with the values it had.
hook_write_failed=""
if ! install_hook "$worktree_config" pre-commit  hk-pre-commit  'bash .githooks/pre-commit'; then
    hook_write_failed=hk-pre-commit
elif ! install_hook "$worktree_config" post-checkout hk-post-checkout 'bash .githooks/post-checkout'; then
    hook_write_failed=hk-post-checkout
elif ! install_hook "$worktree_config" post-merge hk-post-merge 'bash .githooks/post-merge'; then
    hook_write_failed=hk-post-merge
elif ! install_hook "$worktree_config" pre-push    hk-pre-push    'bash .githooks/pre-push'; then
    hook_write_failed=hk-pre-push
fi
if [[ -n "$hook_write_failed" ]]; then
    # The migration takes things away only when it can finish: a failure
    # after a removal puts the removed entries and the removed paths back,
    # so the checkout is left the way it was found.
    rollback_rc=0
    git_layout_rollback_migration \
        "$worktree_config" "$worktree_config" "$local_hooks_path" \
        "$shared_config" "$shared_hooks_path_removed" || rollback_rc=$?
    if [[ "$rollback_rc" == "0" ]]; then
        die "could not write the hook entry $hook_write_failed into $worktree_config — the hook entries and the hooks paths were put back, so the hooks that ran before still run; fix the file and run this again"
    fi
    if [[ "$rollback_rc" == "1" ]]; then
        die "could not write the hook entry $hook_write_failed into $worktree_config — the hook entries were put back, but the hooks paths could not be: this checkout runs no hooks until the migration succeeds; fix the file and run this again"
    fi
    die "could not write the hook entry $hook_write_failed into $worktree_config — AND the hook entries could not be put back: the hooks paths stay away on purpose, because a checkout that has both the old hooks path and the entries the migration wrote runs its hooks twice; this checkout runs no hooks until the migration succeeds; fix the file and run this again"
fi

# ── Switch the extension on — the LAST write ───────────────────────────────
#
# It is repo-wide but inert on its own: without a --worktree value, every
# worktree still reads the shared config exactly as before. With the bare flag
# already in place, it stays inert: every worktree reads `core.bare = false`
# from its own config, which is what it said before the switch.
# The switch is read the way Git reads it: "yes", "on" and "1" are the
# boolean true, so a repository that already has it on is not written to
# again. The read happens in the layout helper, which refuses a value Git
# cannot read — so the value this script acts on is one Git accepts. The
# write is what the shared config is for, and it is checked.
#
# It is the LAST write on purpose: a checkout that has both the old hooks
# path and the new entries runs its hooks TWICE, and the switch is what makes
# the new entries visible — so the path has to be gone before it goes on.
#
# And a switch that cannot be written puts the hooks paths BACK: the checkout
# keeps running the hooks it ran before. The entries stay where they are —
# they are COMPLETE, and with the extension still off they are inert.
if [[ "$GIT_LAYOUT_WORKTREE_CONFIG_SWITCH" != "true" ]]; then
    # git-config-shared: the extension is a repo-wide switch — it belongs in the
    # shared config of the whole repository, and the ADR that describes it says
    # so: docs/decisions/2026-10-23-the-bare-flag-lives-in-the-worktree-config.md
    #
    # A switch that cannot be written is a repair that did not happen: the
    # hook entries written above stay inert, so the refusal names the file
    # that refused the write.
    if ! git config extensions.worktreeConfig true; then
        if git_layout_rollback_hooks_paths \
            "$worktree_config" "$local_hooks_path" \
            "$shared_config" "$shared_hooks_path_removed"; then
            die "could not write extensions.worktreeConfig into $shared_config — the hooks paths were put back, so the hooks that ran before still run; fix the file and run this again"
        fi
        die "could not write extensions.worktreeConfig into $shared_config — AND the hooks paths could not be put back: this checkout runs no hooks until the migration succeeds; fix $shared_config and run this again"
    fi
    echo "enabled extensions.worktreeConfig (repo-wide; every worktree kept core.bare = false)"
fi

# ── Check the result, in Git's own words ────────────────────────────────────
# The bare repository's main entry is EXPECTED to answer `true` — it is the
# repository, not a worktree of it. Every other worktree has to answer
# `false`: that is what "a worktree that works" looks like in Git's words.
if [[ "$is_bare_main_entry" == "true" ]]; then
    if [[ "$(git rev-parse --is-bare-repository 2>/dev/null || echo unknown)" != "true" ]]; then
        die "the bare repository's main entry does not answer 'true' — check $shared_config"
    fi
elif [[ "$(git rev-parse --is-bare-repository 2>/dev/null || echo unknown)" != "false" ]]; then
    die "this worktree is still treated as a bare repository — check $worktree_config"
fi

for event in pre-commit post-checkout post-merge pre-push; do
    found=false
    while IFS= read -r line; do
        key="${line%% *}"; val="${line#* }"
        [[ "$val" == "$event" ]] || continue
        found=true
        break
    done < <(git config --file "$worktree_config" --get-regexp '^hook\.hk-.*\.event$' 2>/dev/null || true)
    if [[ "$found" != "true" ]]; then
        die "hook $event is not installed in $worktree_config"
    fi
done

shared_bare_after="$(git config --file "$shared_config" --get core.bare || true)"
if [[ "$shared_bare_before" != "$shared_bare_after" ]]; then
    die "the shared config's core.bare changed ('$shared_bare_before' -> '$shared_bare_after')"
fi

echo "core.bare -> false (every worktree), hooks -> worktree config ($worktree_config); the shared config carries the repo-wide switch"

# The SSH keepalive for the pre-push hook is NOT set here: it lives in the
# SHARED config, written by `just setup-hooks`, because it is harmless in every
# worktree and a per-worktree copy had to be applied by hand — so a fresh
# worktree could still lose the connection during a long pre-push (git's SSH
# connection idles while the hook runs detekt, GitHub closes it, and the push
# fails with 141). A worktree that already has its own core.sshCommand keeps
# it: the value may carry a different binary, a port or an identity.

if [[ ! -d .githooks ]]; then
    echo "WARNING: this branch has no .githooks directory — hooks will not run here." >&2
    echo "         That is the case for older branches, not a failure of this script." >&2
fi

# ── The local environment file ───────────────────────────────────────────────
#
# `.env` holds the secrets a local run needs (API tokens, the Android signing
# material) and it is gitignored, so it lives in ONE place — the canonical
# checkout — and every worktree needs its own copy of it. A worktree without
# it fails at the first command that reads a token, and the failure names the
# missing variable, not the missing file.
#
# The copy is not tracked (`.env` is in .gitignore) and it is not overwritten:
# a file that already exists here was put there by hand, and replacing it with
# the canonical one would swap one set of secrets for another.
#
# The source is the CANONICAL checkout — the one place the repository's .env
# lives — and never this worktree's own file.
#
# The canonical root is not always the parent of the common dir: the common
# dir is the shared .git, and it sits INSIDE the canonical checkout
# (…/checkout/.git), BESIDE it (…/checkout.git — a separate git dir), or, for
# the bare repository's own main entry, in it. The helper resolved the
# candidates in that order, and the first one that holds a .env is the source.
canonical_roots=("${GIT_LAYOUT_CANONICAL_ROOTS[@]}")

env_source=""
for candidate in "${canonical_roots[@]}"; do
    if [[ -f "$candidate/.env" ]]; then
        env_source="$candidate"
        break
    fi
done

if [[ -z "$env_source" ]]; then
    echo ".env        -> not found in ${canonical_roots[0]} (nothing to copy)"
elif [[ -f "$root/.env" ]]; then
    echo ".env        -> already here (kept as it is)"
else
    cp "$env_source/.env" "$root/.env"
    chmod 600 "$root/.env"
    echo ".env        -> copied from $env_source"
fi

# ── The local Python environment ─────────────────────────────────────────────
#
# The gate suite is Python, and the gate CLI is an EDITABLE install of
# scripts/src/: a venv made in one checkout resolves `import sgate` to the tree
# it was installed from. A shared venv therefore makes every worktree judge
# the tree that venv was made for — which is how a gate reports about a
# checkout that is not in front of you.
#
# So this worktree gets its own venv, named after the worktree, and the
# installer is the one CI uses (scripts/ci/setup-local-tools.sh) — one
# arrangement, so a local run and a CI run of the same gate agree.
#
# The install needs the network (uv resolves the packages; actionlint is a
# release download). A failure here is reported and the worktree stays usable:
# the gates that need the venv will say which tool is missing.
#
# Where the venv goes is the caller's decision: SINGULARITY_TOOLS_VENV names
# it, and without that variable the venv is named after the worktree. The
# variable used to be forwarded to the installer and ignored here — so the
# documented knob had no effect on the one thing it was documented to choose.
# The installer now decides by itself (its default is that same per-checkout
# path), which is also what lets it refuse a venv that serves another
# checkout instead of taking it over.
if [[ -n "${SINGULARITY_TOOLS_VENV:-}" ]]; then
    venv="$SINGULARITY_TOOLS_VENV"
else
    venv="$HOME/.venvs/singularity-todo-$(basename "$root")"
fi
if [[ -x "$venv/bin/python" ]]; then
    echo "Python venv  -> $venv (already there)"
else
    echo "Python venv  -> $venv"
    # The installer is not told the path: its own default is the per-checkout
    # path above, and passing that path explicitly would turn the installer's
    # refusal to take over a venv that serves another checkout into a takeover.
    # A caller who set SINGULARITY_TOOLS_VENV keeps it — it is inherited.
    # The installer's own words are kept: a refusal (the venv there serves
    # another checkout) and a missing tool are different problems, and this
    # script must not report them as one.
    if install_output="$(bash "$root/scripts/ci/setup-local-tools.sh" 2>&1)"; then
        echo "                ready: export PATH=\"$venv/bin:\$PATH\""
    else
        echo "                could not be created — the installer says why:" >&2
        echo "$install_output" >&2
    fi
fi

guh="$("$root/scripts/setup-gradle-home.sh")"
echo "Gradle user home -> $guh"
echo
echo "Use ./gw instead of ./gradlew, and ./gw --stop instead of ./gradlew --stop."
