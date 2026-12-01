#!/usr/bin/env bash
#
# scripts/doctor.sh — one call that says whether this checkout is sound.
#
# Usage:
#     scripts/doctor.sh          # diagnose: print every invariant and its verdict
#     scripts/doctor.sh --fix    # diagnose, then repair what can be repaired safely
#
# Why this exists
#
# The checkout is shared: one canonical clone, ~20 worktrees, all of them
# writing into the SAME common .git/config. Any `git config` run from any of
# them lands there — including a `git config` that a TEST runs inside a
# throwaway repository, because a test that inherits GIT_DIR writes to
# whatever GIT_DIR points at.
#
# The damage is invisible until it is expensive:
#
#   - `core.bare = true` makes every worktree of the clone a bare repository:
#     `git status` refuses, `git diff` refuses, and the tree cannot be judged;
#   - a lost `core.hooksPath` means git silently runs NO hooks — the pre-push
#     verdict does not happen, and nothing says so;
#   - a lost or replaced `core.sshCommand` takes the keepalive with it, and
#     the push dies with 141 after the hook already said the tree was clean.
#
# Each of these was diagnosed from scratch, three times, because the symptom
# (a push that sends nothing, a commit that refuses) does not name the cause.
# This script answers "is this checkout sound?" in one call.
#
# The invariants are deliberately few, and each one is a value whose absence
# or wrongness has already cost a session:
#
#   1. the checkout is not bare;
#   2. required hooks are installed in THIS worktree's own config.worktree as
#      Git config hooks (hook.<name>.command/event), and extensions.worktreeConfig
#      is enabled so git can see them; a shared absolute core.hooksPath is the
#      old cross-worktree defect, and no installed hooks means git runs none;
#   3. core.sshCommand, when set, carries the keepalive;
#   4. the remote is configured;
#   5. the Gradle wrapper is private per worktree (./gw), so one worktree's
#      `./gradlew --stop` cannot kill another's daemons;
#   6. the gate tooling serves this checkout — the gate CLI is an editable
#      install of scripts/src/, so an install that serves another checkout
#      measures that tree and reports the verdict as this one's.
#
# Exit code: 0 when every invariant holds, 1 when at least one does not.
# `--fix` repairs the worktree-local invariants it can prove safe (bare flag,
# worktree config hook installation) and only when the target is known to
# exist. It never touches core.sshCommand when a value is already there: a
# configured value may carry a different binary, a port or an identity, and
# overwriting it would break the push in a way nobody would read as this.
#
# WHERE THE REPAIRS ARE WRITTEN — per worktree, never the shared config
#
# Every repair lands in THIS worktree's own `config.worktree`, written with
# `git config --file <that file>`. The shared config (the common dir's
# `config`) is never written: it belongs to every worktree of the clone at
# once, so a repair written there is a repair applied to twenty checkouts,
# none of which asked for it.
#
# That is not a style preference; it is the difference between a repair and
# the damage the doctor exists to prevent:
#
#   - a `core.hooksPath` written into the shared config makes every worktree
#     run ONE checkout's hooks — the very thing scripts/setup-worktree.sh
#     exists to prevent (ADR: the hooks of a checkout you are not working in);
#   - a `core.bare = false` written into the shared config un-bares the
#     repository for every worktree at once (ADR
#     `docs/decisions/2026-10-23-the-bare-flag-lives-in-the-worktree-config.md`);
#   - and an ABSOLUTE `core.hooksPath` is wrong by construction: it is right in
#     exactly one checkout. The repository declares the RELATIVE `.githooks`,
#     and the doctor reads that declaration instead of inventing a value — one
#     declaration, two readers (a gate and a doctor that disagree are two
#     policies).
#
# `--file` writes exactly the file it is given: no repository is resolved, the
# destination is this script's decision rather than Git's, and the shared
# config cannot be written by accident. `scripts/setup-worktree.sh` uses the
# same mechanism for the same reason, and both scripts resolve the git dir,
# the common dir and the per-worktree config file the same way — through
# config/git-layout.sh, WITHOUT Git: a bare worktree answers no questions.
#
# The bare repository ITSELF is never un-bared: a `core.bare = false` in the
# main entry of a bare repository turns that repository into a non-bare one,
# and nothing else in the tree would notice. The doctor says so instead.
#
# See docs/decisions/2026-10-23-the-bare-flag-lives-in-the-worktree-config.md
set -uo pipefail

fix=0
for arg in "$@"; do
    case "$arg" in
        --fix) fix=1 ;;
        -h|--help) sed -n '2,86p' "$0"; exit 0 ;;
        *) echo "unknown argument: $arg" >&2; exit 2 ;;
    esac
done

problems=0

in_ci() {
    [[ "${CI:-}" == "true" || "${CI:-}" == "1" ]]
}

report() {
    # report <ok|bad> <what> <detail>
    local state="$1" what="$2" detail="${3:-}"
    if [[ "$state" == "ok" ]]; then
        printf '  OK    %-28s %s\n' "$what" "$detail"
    else
        printf '  BROKEN %-27s %s\n' "$what" "$detail"
        problems=$((problems + 1))
    fi
}

info() {
    # info <what> <detail> — a remark, not an invariant.
    printf '  INFO   %-28s %s\n' "$1" "${2:-}"
}

# Git exports these to a hook it runs. A doctor started inside a hook would
# then judge the repository the hook is about instead of the checkout it
# stands in — the gates scrub the same names (sgate.gatekit.gitenv.tree_env).
unset GIT_DIR GIT_WORK_TREE GIT_COMMON_DIR GIT_INDEX_FILE

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
script_root="$(cd "$script_dir/.." && pwd)"

# ── Where this checkout is ──────────────────────────────────────────────────
#
# The layout is resolved by config/git-layout.sh — the same helper
# scripts/setup-worktree.sh uses, so the two cannot drift apart. It resolves
# WITHOUT Git, because a checkout that Git already considers bare refuses to
# answer questions, and it resolves the same way from the root of a checkout
# and from any subdirectory of it: the answer does not depend on where the
# doctor was started from.
#
# The doctor reports the refusal itself: the helper says on stderr what it
# did not understand, and the doctor prints it as the broken invariant it is.
#
# The helper normally sits next to this script, in the checkout it lives in
# (config/git-layout.sh). GIT_LAYOUT_HELPER names it when the checkout does
# not carry it — a checkout whose `config` is a FILE (the bare repository's
# own main entry), for instance.
helper="${GIT_LAYOUT_HELPER:-$script_root/config/git-layout.sh}"
if [[ ! -f "$helper" ]]; then
    echo "checkout doctor: the layout helper is missing: $helper" >&2
    exit 1
fi
GIT_LAYOUT_DEFER=1
# shellcheck source=../config/git-layout.sh
. "$helper"
unset GIT_LAYOUT_DEFER

# The helper refuses a repository it cannot read, and says on stderr what it
# did not understand. The doctor repeats that refusal as the broken invariant
# it is: a checkout whose config holds a value git cannot read is not a
# checkout that works, and "no git repository here" would send the operator
# looking in the wrong place entirely.
layout_log="$(mktemp "${TMPDIR:-/tmp}/checkout-doctor-layout.XXXXXX")"
if ! git_layout_resolve 2>"$layout_log"; then
    layout_reason="$(sed -n '1p' "$layout_log")"
    rm -f "$layout_log"
    echo "=== checkout doctor: $PWD ==="
    echo ""
    if [[ -n "$layout_reason" ]]; then
        report bad "repository" "${layout_reason#ERROR: }"
    else
        report bad "repository" "no git repository here — the doctor judges a checkout"
    fi
    echo ""
    echo "checkout doctor: $problems broken invariant(s) — the lines above say which"
    exit 1
fi
rm -f "$layout_log"

repo_root="$GIT_LAYOUT_ROOT"
git_dir="$GIT_LAYOUT_GIT_DIR"
common_dir="$GIT_LAYOUT_COMMON_DIR"
shared_config="$GIT_LAYOUT_SHARED_CONFIG"
worktree_config="$GIT_LAYOUT_WORKTREE_CONFIG"
main_root="$GIT_LAYOUT_MAIN_ROOT"

# Everything below runs in the checkout itself, so that no answer depends on
# the directory the doctor was started from.
cd "$repo_root" || {
    echo "checkout doctor: cannot enter $repo_root" >&2
    exit 1
}

# ── Reading the configuration ──────────────────────────────────────────────
#
# `extensions.worktreeConfig` is repo-wide: it is the switch that makes the
# per-worktree config visible to Git at all. Until it is on, a
# `config.worktree` is inert — and a repair written into an inert file is
# not a repair. The doctor therefore says so when it writes one.
#
# The switch is read the way Git reads it: "yes", "on" and "1" are the
# boolean true, so a repository whose switch is written in one of those
# spellings is switched ON. A raw `--get` answers "true" for one spelling
# only, and reports a repository that works as broken.
#
# A value Git cannot read is not read as "off" either: the layout above
# refuses such a repository and names the value, so the doctor reports the
# broken repository instead of a switch that is switched off.
worktree_config_on="$GIT_LAYOUT_WORKTREE_CONFIG_SWITCH"

read_config() {
    # read_config <key> — the effective value, in the order Git reads them.
    local key="$1" value=""
    value="$(git config --get "$key" 2>/dev/null || true)"
    if [[ -z "$value" ]]; then
        if [[ "$worktree_config_on" == "true" && -f "$worktree_config" ]]; then
            value="$(git config --file "$worktree_config" --get "$key" 2>/dev/null || true)"
        fi
        if [[ -z "$value" ]]; then
            value="$(git config --file "$shared_config" --get "$key" 2>/dev/null || true)"
        fi
    fi
    printf '%s' "$value"
}

read_json_string() {
    # read_json_string <file> <key> — a string value out of a JSON file.
    local file="$1" key="$2" value=""
    if command -v python3 >/dev/null 2>&1; then
        value="$(python3 -c '
import json, sys
try:
    with open(sys.argv[1], encoding="utf-8") as handle:
        data = json.load(handle)
except Exception:
    sys.exit(1)
value = data.get(sys.argv[2])
print(value if isinstance(value, str) else "")
' "$file" "$key" 2>/dev/null || true)"
    fi
    if [[ -z "$value" ]] && command -v jq >/dev/null 2>&1; then
        value="$(jq -r --arg key "$key" '.[$key] // empty | select(type == "string")' \
            "$file" 2>/dev/null || true)"
    fi
    if [[ -z "$value" ]]; then
        value="$(sed -n "s/.*\"$key\"[[:space:]]*:[[:space:]]*\"\([^\"]*\)\".*/\1/p" \
            "$file" 2>/dev/null | head -n 1)"
    fi
    printf '%s' "$value"
}

resolve_against_root() {
    # A relative path is resolved by Git against the top level of the work
    # tree — never against the directory the doctor happens to run in.
    local path="$1"
    if [[ "$path" == /* ]]; then
        printf '%s' "$path"
    else
        printf '%s' "$repo_root/$path"
    fi
}

resolved_path() {
    # The physical path of a path: symlinks resolved.
    #
    # Two answers to "where is this checkout?" that differ by a symlink are
    # the same checkout, and a comparison that says otherwise reports a
    # difference that is not there.
    readlink -f "$1" 2>/dev/null || printf '%s' "$1"
}

write_worktree_config() {
    # write_worktree_config <key> <value> — into THIS worktree's own config.
    # `--file` writes exactly the file it is given: no repository is resolved,
    # no shared config is reachable, and a worktree that Git considers bare
    # cannot redirect the write somewhere else.
    mkdir -p "$(dirname "$worktree_config")" 2>/dev/null || true
    git config --file "$worktree_config" "$1" "$2"
}

note_inert_worktree_config() {
    if [[ "$worktree_config_on" != "true" ]]; then
        echo "        NOTE: extensions.worktreeConfig is off — a per-worktree config is inert until it is on;"
        echo "              scripts/setup-worktree.sh enables it, in the order that keeps every worktree working."
    fi
}

echo "=== checkout doctor: $repo_root ==="
echo "  git dir:     $git_dir"
echo "  common dir:  $common_dir"
echo "  main root:   $main_root"
echo "  config:      $shared_config (last written $(stat -c '%y' "$shared_config" 2>/dev/null | cut -d. -f1))"
echo "  worktree:    $worktree_config"
echo ""

# ── 1. the checkout is not bare ─────────────────────────────────────────────
bare="$(git rev-parse --is-bare-repository 2>/dev/null || echo unknown)"
if [[ "$bare" != "true" && "$bare" != "false" ]]; then
    bare_value="$(read_config core.bare)"
    [[ "$bare_value" == "true" ]] && bare="true"
    [[ "$bare_value" == "false" ]] && bare="false"
fi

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
# repairable".
#
# It matters, because a `core.bare = false` written in the main entry's own
# per-worktree config turns the bare repository into a non-bare one — and
# nothing else in the tree would notice. The helper resolved which of the two
# this is, by the shape of the tree and by the repository's own record of how
# it was created (core.logallrefupdates): GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE
# is false for the bare repository's own main entry.
is_bare_main_entry=false
if [[ "$git_dir" == "$common_dir" && "$GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE" != "true" ]]; then
    is_bare_main_entry=true
fi

if [[ "$bare" == "false" ]]; then
    report ok "not bare" ""
elif [[ "$is_bare_main_entry" == "true" ]]; then
    report bad "not bare" "core.bare=true — this is the bare repository ITSELF, not a worktree of it; the bare flag is left alone (a core.bare=false here would turn the bare repository into a non-bare one, and nothing else would notice)"
else
    report bad "not bare" "core.bare=$bare — every command in this checkout will refuse"
    if [[ "$fix" == "1" ]]; then
        if write_worktree_config core.bare false; then
            echo "        written: core.bare=false (in $worktree_config — the shared config is untouched)"
            note_inert_worktree_config
        else
            echo "        NOT fixed: git refused the write to $worktree_config"
        fi
    fi
fi

# ── 2. the hooks are installed in this worktree's own config ───────────────
required_events=(pre-commit post-checkout post-merge pre-push)
expected_cmd_for() {
    case "$1" in
        pre-commit)   echo 'bash .githooks/pre-commit' ;;
        post-checkout) echo 'bash .githooks/post-checkout' ;;
        post-merge)   echo 'bash .githooks/post-merge' ;;
        pre-push)     echo 'bash .githooks/pre-push' ;;
        *)            echo '' ;;
    esac
}

hooks_broken=false
# A switch that git cannot read never reaches this point: the layout is
# resolved before, and the layout refuses a repository whose config holds a
# value git cannot read — it names the value in git's own words. So the state
# here is an answer or silence, and silence is the only thing to report.
if [[ "$worktree_config_on" != "true" ]] && ! in_ci; then
    report bad "worktree hooks" "extensions.worktreeConfig is not enabled — git cannot see config.worktree hook installation"
    hooks_broken=true
fi

for event in "${required_events[@]}"; do
    expected_cmd="$(expected_cmd_for "$event")"
    found_cmd=""
    if [[ -f "$worktree_config" ]]; then
        # Find hook.<name>.event == $event, then read hook.<name>.command.
        while IFS= read -r line; do
            key="${line%% *}"
            val="${line#* }"
            [[ "$val" == "$event" ]] || continue
            name="${key#hook.}"; name="${name%.event}"
            found_cmd="$(git config --file "$worktree_config" --get "hook.${name}.command" 2>/dev/null || true)"
            break
        done < <(git config --file "$worktree_config" --get-regexp '^hook\.hk-.*\.event$' 2>/dev/null || true)
    fi
    if [[ -z "$found_cmd" ]]; then
        if ! in_ci; then
            report bad "hook $event" "not installed in $worktree_config"
            hooks_broken=true
        fi
    elif [[ "$found_cmd" != "$expected_cmd" ]]; then
        report bad "hook $event" "$found_cmd (expected $expected_cmd)"
        hooks_broken=true
    else
        report ok "hook $event" "worktree config"
    fi
done

shared_hooks_path="$(git config --file "$shared_config" --get core.hooksPath 2>/dev/null || true)"
if [[ -n "$shared_hooks_path" ]]; then
    if [[ "$shared_hooks_path" == /* ]]; then
        report bad "shared core.hooksPath" "$shared_hooks_path — absolute path makes every worktree run another checkout's hooks"
        hooks_broken=true
    elif [[ "$shared_hooks_path" == ".githooks" ]]; then
        report bad "shared core.hooksPath" "$shared_hooks_path — obsolete; hooks are installed as worktree config hooks"
        hooks_broken=true
    fi
fi

# The same key in THIS worktree's own config is a defect for the same
# reason, and it is worse here: it shadows the hooks the lines above report
# as installed. Git runs the hooks of the path this key names, so the
# worktree config hooks never run at all — and the checkout looks healthy
# while it runs nothing. The gate says the same about this key
# (scripts/check-hooks-path.py), and the two have to say the same thing.
worktree_hooks_path="$(git config --file "$worktree_config" --get core.hooksPath 2>/dev/null || true)"
if [[ -n "$worktree_hooks_path" ]]; then
    report bad "worktree core.hooksPath" "$worktree_hooks_path — git runs the hooks of THIS path, so the worktree config hooks never run"
    hooks_broken=true
fi

# ── The obsolete shared hooks path ──────────────────────────────────────────
#
# The old installation wrote an ABSOLUTE `core.hooksPath` into the shared
# config: the canonical checkout's `.githooks` (or its `.git/hooks`). The
# value was resolved to a real path, and it names a checkout that is not
# necessarily the one the doctor runs in — a migration that only knows its own
# checkout does not recognise it, and the value survives the migration, and
# the gate rejects EVERY absolute shared hooksPath.
#
# So the value is compared the way the old installation wrote it: resolved.
# GIT_LAYOUT_LEGACY_HOOKS_PATHS holds the paths it could have been — the
# canonical checkout's, and the obsolete relative `.githooks`.
#
# An absolute shared hooksPath is removed whatever it points at: it is a
# defect in this model (the repository's own hooks are installed as worktree
# config hooks), and the gate the doctor repairs says so too.
is_obsolete_shared_hooks_path() {  # <value>
    local value="$1" candidate resolved_value resolved_candidate
    if [[ "$value" != /* ]]; then
        [[ "$value" == ".githooks" ]] && return 0
        return 1
    fi
    resolved_value="$(readlink -f "$value" 2>/dev/null || printf '%s' "$value")"
    for candidate in "${GIT_LAYOUT_LEGACY_HOOKS_PATHS[@]}"; do
        [[ "$candidate" == /* ]] || continue
        resolved_candidate="$(readlink -f "$candidate" 2>/dev/null || printf '%s' "$candidate")"
        [[ "$resolved_value" == "$resolved_candidate" ]] && return 0
    done
    return 1
}

remove_obsolete_shared_hooks_path() {
    local value="$1"
    [[ -n "$value" ]] || return 0
    if [[ "$value" == /* ]] || is_obsolete_shared_hooks_path "$value"; then
        # The removal is CHECKED, not assumed: a shared config that refuses
        # the write leaves the old absolute hooksPath exactly where it was,
        # and every worktree of the repository keeps running another
        # checkout's hooks while the repair reports success. The file that
        # refused the write is named.
        if ! git_layout_unset_config_key "$shared_config" core.hooksPath; then
            echo "        NOT repaired: core.hooksPath could not be removed from:"
            echo "                    $shared_config"
            echo "                  the old hooks path is still in place — fix the file and run again"
            return 1
        fi
        if is_obsolete_shared_hooks_path "$value"; then
            echo "        removed the shared core.hooksPath=$value (the old installation wrote it; hooks are installed as worktree config hooks now)"
        else
            echo "        removed the shared core.hooksPath=$value (a shared hooks path is a defect in this model — restore it if it was yours)"
        fi
    fi
    return 0
}

if [[ "$hooks_broken" == "true" && "$fix" == "1" ]]; then
    git_version_raw="$(git --version | grep -oE '[0-9]+\.[0-9]+(\.[0-9]+)?' | head -1)"
    git_major="${git_version_raw%%.*}"
    git_minor_patch="${git_version_raw#*.}"
    git_minor="${git_minor_patch%%.*}"
    if [[ "$git_major" -lt 2 || ( "$git_major" -eq 2 && "$git_minor" -lt 54 ) ]]; then
        echo "        NOT repaired: git $git_version_raw does not support config-based hooks (needs Git >= 2.54)"
    else
        missing_hook_script=false
        for event in "${required_events[@]}"; do
            if [[ ! -x "$repo_root/.githooks/$event" ]]; then
                echo "        NOT repaired: $repo_root/.githooks/$event is missing or not executable"
                missing_hook_script=true
            fi
        done
        if [[ "$missing_hook_script" != "true" ]]; then
            # ── The migration order: every worktree first, then the hooks ──
            #
            # `extensions.worktreeConfig` is repo-wide: the moment it is on,
            # every worktree reads `core.bare` from its OWN config.worktree.
            # A worktree whose file does not say `core.bare = false` falls
            # back to the shared value, and where the shared value says `true`
            # that worktree becomes a bare repository — `git status`, `git add`
            # and `git commit` refuse, and the checkout that caused the damage
            # is the one that still looks fine.
            #
            # So every worktree gets its bare flag BEFORE the switch is
            # switched on. scripts/setup-worktree.sh and `just setup-hooks` do
            # the same thing in the same order; a repair that changes that
            # order breaks the worktrees nobody asked it about.
            #
            # The list of worktrees is: this one, every LINKED one, and the
            # PRIMARY one. The primary is the work tree the repository was
            # cloned into, and its own config file is the common dir's
            # `config.worktree` — the linked-worktree loop does not cover it,
            # so a migration run from a linked worktree leaves the primary
            # reading the shared `core.bare`, and the primary breaks.
            #
            # The bare repository's own main entry is left alone: it is the
            # repository, not a worktree of it, and a `core.bare = false`
            # written there would turn the bare repository into a non-bare one.
            # GIT_LAYOUT_PRIMARY_WORKTREE_ROOT is empty in that case.
            #
            # And the preparation is FAIL-CLOSED: a worktree whose config file
            # refuses the write stays broken, and a switch that is turned on
            # anyway turns every worktree that was not prepared into a bare
            # repository. So the switch is only turned on when every write
            # succeeded, and the worktrees that failed are named.
            prepared=0
            failed=()
            prepare_worktree_config() {  # <config file>
                local config_file="$1"
                if git config --file "$config_file" core.bare false >/dev/null 2>&1; then
                    prepared=$((prepared + 1))
                else
                    failed+=("$config_file")
                fi
            }
            if [[ "$is_bare_main_entry" != "true" ]]; then
                prepare_worktree_config "$worktree_config"
            fi
            for linked_git_dir in "$common_dir"/worktrees/*; do
                [[ -d "$linked_git_dir" ]] || continue
                prepare_worktree_config "$linked_git_dir/config.worktree"
            done
            # The primary worktree's config file is the common dir's own
            # config.worktree — the same file the bare repository's main entry
            # would use, which is why the primary is prepared only when the
            # main entry is an ordinary checkout. The FACT is what decides it
            # (GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE); the root of the primary is
            # only reported, and a checkout with a separate git dir has no root
            # to report while its main entry is a work tree all the same.
            if [[ "$GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE" == "true" \
                && "$worktree_config" != "$common_dir/config.worktree" ]]; then
                prepare_worktree_config "$common_dir/config.worktree"
            fi
            if [[ ${#failed[@]} -gt 0 ]]; then
                echo "        NOT repaired: core.bare=false could not be written into:"
                for failed_config in "${failed[@]}"; do
                    echo "                    $failed_config"
                done
                echo "                  the switch stays off — turning it on now would break those worktrees"
            elif ! git_layout_snapshot_managed_hooks "$worktree_config"; then
                # The values the hook entries are about to overwrite are
                # recorded BEFORE anything is taken away, so that a repair
                # that fails afterwards can put them back. A file that cannot
                # be read stops the repair here, while there is still nothing
                # to put back.
                echo "        NOT repaired: the hook entries in $worktree_config could not be read."
                echo "                    Nothing was taken away, and the hooks that ran before still run"
            else
                echo "        prepared: core.bare=false in $prepared worktree config(s) (before the switch)"
                # ── The order the three implementations share ──────────────────
                #
                # 1. every worktree's bare flag is written (above),
                # 2. the obsolete hooks paths are removed,
                # 3. this worktree's hook entries are written,
                # 4. and the repo-wide switch goes on LAST.
                #
                # The switch sits where it sits because of WHAT IT MAKES VISIBLE:
                # until it is on, the per-worktree config is INERT, so the hook
                # entries written in step 3 are not the ones Git runs yet. And a
                # checkout that has BOTH the old hooks path and the new entries
                # runs its hooks TWICE — the configured hook first, the hook in
                # the hooks directory last (git-hook(1), git 2.54+; measured on
                # git 2.56).
                #
                # The paths go before the ENTRIES, and not only before the
                # switch. With the extension off, an entry written into the
                # per-worktree config is inert — but with the extension ALREADY
                # on, the very same entry is LIVE, and a live entry next to the
                # old hooks path runs the hook twice. So the entries are written
                # only after the paths are gone, in every case.
                #
                # A removal that did not happen stops the repair before the
                # entries are written: the old path is then still in place, the
                # old hooks keep running, and no entry is written next to it.
                # And a write that fails puts the entries and the paths back,
                # so the checkout keeps running the hooks it ran before.
                # scripts/setup-worktree.sh and `just setup-hooks` do the same
                # thing in the same order.
                local_hooks_path="$(git config --file "$worktree_config" --get core.hooksPath 2>/dev/null || true)"
                hooks_path_removed=true
                if ! git_layout_unset_config_key "$worktree_config" core.hooksPath; then
                    hooks_path_removed=false
                    echo "        NOT repaired: core.hooksPath could not be removed from:"
                    echo "                    $worktree_config"
                    echo "                  the old hooks path is still in place — it still runs the hooks, no hook entry is written next to it, and the switch stays off"
                fi
                shared_hooks_path_removed=""
                if [[ "$hooks_path_removed" == "true" ]]; then
                    shared_hooks_path="$(git config --file "$shared_config" --get core.hooksPath 2>/dev/null || true)"
                    if [[ -n "$shared_hooks_path" ]] \
                        && { [[ "$shared_hooks_path" == /* ]] || is_obsolete_shared_hooks_path "$shared_hooks_path"; }; then
                        if remove_obsolete_shared_hooks_path "$shared_hooks_path"; then
                            shared_hooks_path_removed="$shared_hooks_path"
                        else
                            hooks_path_removed=false
                            # The repair takes things away only when it can
                            # finish: a failure after a removal puts the
                            # removed path back, so the checkout is left the
                            # way it was found.
                            if git_layout_rollback_hooks_paths \
                                "$worktree_config" "$local_hooks_path" \
                                "$shared_config" ""; then
                                echo "                  the hooks path of this worktree was put back"
                            else
                                echo "                  AND the hooks path of this worktree could not be put back"
                            fi
                        fi
                    fi
                fi
                if [[ "$hooks_path_removed" == "true" ]]; then
                    # ── The hook entries — after the obsolete hooks paths ─────
                    #
                    # The entries are written LAST of the two, and they are
                    # written only when the paths are gone: an entry that is
                    # live next to the old hooks path runs the hook twice, and
                    # the entries are live whenever the extension is ALREADY on.
                    #
                    # The writes are CHECKED, and the entries were made
                    # reversible above — before anything was taken away — so
                    # an entry that was not there before has to go away again
                    # if the repair fails, and one that was there has to come
                    # back with the values it had.
                    hook_write_failed=""
                    for event in "${required_events[@]}"; do
                        expected_cmd="$(expected_cmd_for "$event")"
                        hook_name="hk-${event}"
                        if ! git config --file "$worktree_config" "hook.${hook_name}.command" "$expected_cmd" \
                            || ! git config --file "$worktree_config" "hook.${hook_name}.event" "$event"; then
                            hook_write_failed="$hook_name"
                            break
                        fi
                    done
                    if [[ -n "$hook_write_failed" ]]; then
                        echo "        NOT repaired: the hook entry $hook_write_failed could not be written into:"
                        echo "                    $worktree_config"
                        echo "                  this worktree's hooks are not installed — fix the file and run again"
                        rollback_rc=0
                        git_layout_rollback_migration \
                            "$worktree_config" "$worktree_config" "$local_hooks_path" \
                            "$shared_config" "$shared_hooks_path_removed" || rollback_rc=$?
                        if [[ "$rollback_rc" == "0" ]]; then
                            echo "                  the hook entries and the hooks paths were put back, so the hooks that ran before still run"
                        elif [[ "$rollback_rc" == "1" ]]; then
                            echo "                  the hook entries were put back, but the hooks paths could not be: this checkout runs no hooks until the repair succeeds"
                        else
                            echo "                  AND the hook entries could not be put back: the hooks paths stay away on purpose, because a checkout that has both the old hooks path and the entries the repair wrote runs its hooks twice; this checkout runs no hooks until the repair succeeds"
                        fi
                    else
                        # ── The switch — the LAST write ─────────────────────────
                        #
                        # The switch is what makes the hook entries visible at
                        # all: without it, every worktree keeps reading the
                        # shared config and the entries written above stay
                        # inert. So a switch that cannot be written is a repair
                        # that did not happen — and it is reported as one,
                        # naming the file that refused the write.
                        #
                        # It is read the way Git reads it: "yes", "on" and "1"
                        # are the boolean true, so a repository that already has
                        # it on is not written to again — a write that cannot
                        # land is not an error then, and the repair does not
                        # report a failure that did not happen.
                        worktree_config_switch_state="$(git_layout_config_bool_state "$shared_config" extensions.worktreeConfig)"
                        switch_is_on=false
                        if [[ "$worktree_config_switch_state" == "true" ]]; then
                            echo "        extensions.worktreeConfig is already on in $shared_config"
                            switch_is_on=true
                        else
                            # git-config-shared: the extension is a repo-wide switch — it belongs in the
                            # shared config of the whole repository, and the ADR that describes it says
                            # so: docs/decisions/2026-11-30-worktree-scoped-git-config-hooks.md
                            #
                            # A switch that cannot be written is a repair that did not happen: the
                            # hook entries written above stay inert, so the refusal names the file
                            # that refused the write.
                            if ! git config extensions.worktreeConfig true; then
                                echo "        NOT repaired: extensions.worktreeConfig could not be written into:"
                                echo "                    $shared_config"
                                echo "                  the hooks stay inert until the switch is on — fix the file and run again"
                                # The entries stay where they are: they are
                                # COMPLETE, and with the extension still off
                                # they are inert. Only the paths have to go
                                # back — a checkout whose old hooks are gone
                                # and whose new hooks are invisible runs NO
                                # hooks at all.
                                if git_layout_rollback_hooks_paths \
                                    "$worktree_config" "$local_hooks_path" \
                                    "$shared_config" "$shared_hooks_path_removed"; then
                                    echo "                  the hooks paths were put back, so the hooks that ran before still run"
                                else
                                    echo "                  AND the hooks paths could not be put back: this checkout runs no hooks until the repair succeeds"
                                fi
                            else
                                switch_is_on=true
                            fi
                        fi
                        # The repair is COMPLETE only when the switch is on: the
                        # hook entries are written either way, but without the
                        # switch Git does not read them, and the worktree runs
                        # no hooks. So the success is reported only when the
                        # switch is on — a doctor that reported a repair that
                        # did not happen would leave a checkout without hooks
                        # looking healthy.
                        if [[ "$switch_is_on" == "true" ]]; then
                            echo "        repaired: worktree config hooks installed in $worktree_config"
                        fi
                    fi
                fi
            fi
        fi
    fi
fi

# ── 3. the SSH command carries the keepalive ─────────────────────────────────
ssh_command="$(read_config core.sshCommand)"
if [[ -z "$ssh_command" ]]; then
    report bad "core.sshCommand" "not set — a long pre-push can lose the connection (141)"
elif [[ "$ssh_command" == *ServerAliveInterval* ]]; then
    report ok "core.sshCommand" "$ssh_command"
else
    report bad "core.sshCommand" "$ssh_command — no ServerAliveInterval, so the keepalive is gone"
fi

# ── 4. the remote is there ───────────────────────────────────────────────────
remote_url="$(git remote get-url origin 2>/dev/null || echo "")"
if [[ -z "$remote_url" ]]; then
    report bad "remote origin" "not configured — pushes have nowhere to go"
else
    report ok "remote origin" "$remote_url"
fi

# ── 5. the Gradle home is private ────────────────────────────────────────────
if [[ -x "$repo_root/gw" ]]; then
    report ok "private Gradle home" "$repo_root/gw"
else
    report bad "private Gradle home" "$repo_root/gw is missing or not executable"
fi

# ── 6. the gate tooling serves this checkout ────────────────────────────────
#
# The gate suite is an editable install of this repository's `scripts/src`, so
# the install belongs to whichever checkout ran the installer LAST. A gate run
# through a foreign install measures THAT tree: every finding it produces is
# about a repository nobody is working on, and the verdict is reported as this
# checkout's. The symptom names neither the cause nor the checkout — that is
# why the question needs an instrument.
#
# The answer is asked of the tooling, not guessed from the PATH: `sgate
# whereami` prints the checkout the running package belongs to, and the
# package knows where its own files are and nothing else.
#
# The tooling asked is the one NAMED AFTER this checkout — the installer
# names the venv after the checkout for exactly this reason, and refuses to
# take over a venv that serves another one. The name is not the checkout,
# though: two checkouts of the same repository can share a directory name
# (this machine has two "jellyfish"), and then the venv named after one of
# them serves the other. That is the case this invariant exists to catch, and
# it is invisible until the tooling is asked.
#
# Nothing here is repaired by `--fix`. Taking the tooling over from another
# checkout is a decision about somebody else's environment — the installer
# refuses it for the same reason — and a doctor that took it over would
# change what another checkout's gates measure.
#
# The `sgate` on PATH is reported, but not judged: it is the shell's business,
# and a checkout is not broken because a different shell points elsewhere. The
# preflight (`scripts/ci/preflight-gate-tools.sh`) is what fails on a foreign
# install; the doctor says whose tooling this checkout has.
gate_venv="${SINGULARITY_TOOLS_VENV:-$HOME/.venvs/singularity-todo-$(basename "$repo_root")}"
gate_sgate="$gate_venv/bin/sgate"
if [[ ! -x "$gate_sgate" ]]; then
    report bad "gate tooling" "this checkout has no gate tooling of its own ($gate_venv) — install it with 'bash scripts/ci/setup-local-tools.sh' and put $gate_venv/bin on PATH"
else
    gate_root="$("$gate_sgate" whereami 2>/dev/null || true)"
    if [[ -z "$gate_root" ]]; then
        report bad "gate tooling" "$gate_sgate cannot say which checkout it serves — the answer is not guessable from the outside"
    elif [[ "$(resolved_path "$gate_root")" != "$(resolved_path "$repo_root")" ]]; then
        report bad "gate tooling" "$gate_sgate serves $gate_root, not this checkout — a gate run through it measures that tree"
    else
        report ok "gate tooling" "$gate_sgate — serves this checkout"
    fi
fi

sgate_on_path="$(command -v sgate 2>/dev/null || true)"
if [[ -z "$sgate_on_path" ]]; then
    info "sgate on PATH" "not on PATH — the gates run through ./sg, which binds this checkout's own package"
else
    info "sgate on PATH" "$sgate_on_path"
fi

# ── 7. the agent's Bash goes through rtk ─────────────────────────────────────
# Not an invariant of the repository but of the machine: the runtime rewrites
# an agent's Bash call into its rtk equivalent before it runs, so the compact
# output is what reaches the context. The hook lives in the runtime's plugin
# directory, not here, so a machine without it is a machine whose agents pay
# full price for every command — worth saying, not worth failing over.
RTK_HOOKS="${RTK_HOOKS:-$HOME/.minimax/plugins/rtk/hooks/hooks.json}"
if [[ -f "$RTK_HOOKS" ]] && grep -q '"PreToolUse"' "$RTK_HOOKS"; then
    report ok "rtk for Bash" "$RTK_HOOKS"
else
    info "rtk for Bash" "not installed ($RTK_HOOKS) — Bash output is not compressed"
fi

if [[ "$worktree_config_on" != "true" ]]; then
    info "worktree config" "extensions.worktreeConfig is off — the repairs above land in a file Git does not read yet"
fi

echo ""
echo "  worktrees: $(git worktree list 2>/dev/null | wc -l)"
echo "  branch:    $(git rev-parse --abbrev-ref HEAD 2>/dev/null || echo unknown)"
echo "  upstream:  $(git rev-parse --abbrev-ref --symbolic-full-name '@{upstream}' 2>/dev/null || echo none)"

echo ""
if [[ "$problems" == "0" ]]; then
    echo "checkout doctor: every invariant holds"
    exit 0
fi

echo "checkout doctor: $problems broken invariant(s) — the lines above say which"
if [[ "$fix" != "1" ]]; then
    echo "  (run 'scripts/doctor.sh --fix' to repair the ones that are safe to repair)"
fi
exit 1
