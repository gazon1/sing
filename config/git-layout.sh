#!/usr/bin/env bash
#
# config/git-layout.sh — the layout of the checkout the caller stands in.
#
# Sourced, not executed:
#
#     . "$(dirname "${BASH_SOURCE[0]}")/../config/git-layout.sh"
#
# Why this file exists
#
# Two scripts need the same facts about a checkout: scripts/doctor.sh, which
# judges it, and scripts/setup-worktree.sh, which prepares it. Both used to
# resolve those facts on their own, and the two copies did not agree in every
# layout. Knowledge that lives in two places rots silently: one script learns
# a new layout and the other does not, and nothing says which one is right.
#
# So the knowledge lives here, once, and both scripts read it.
#
# WHY WITHOUT A REPOSITORY-RESOLVING GIT
#
# A checkout that Git already considers bare answers no questions:
# `git rev-parse --show-toplevel` refuses in it, and the worktree that
# scripts/setup-worktree.sh repairs may be exactly such a checkout. So this
# resolution reads the FILES, not Git:
#
#   - a linked worktree's `.git` is a FILE that names its git dir;
#   - the main worktree's `.git` IS that git dir (a directory);
#   - the bare repository's own main entry has no `.git` at all — the
#     directory IS the git dir, and it is recognised by what a git dir holds:
#     HEAD, objects/ and refs/;
#   - the common dir — where the shared config and every linked worktree's own
#     directory live — is named by the `commondir` file inside a linked
#     worktree's git dir.
#
# The ONE git call is `git config --file`, and it asks the FILE a question, not
# the repository: it resolves no repository, reads no global and no system
# config, and works in a checkout that git considers bare — which is the
# checkout this file exists for. What it buys is git's OWN reading of a
# config file: the LAST value of a repeated key, a key written without a
# value is the boolean true, and `yes`, `on` and `1` are true as well. A
# hand-written parser that disagrees with git about any of that is a migration
# that acts on a different repository than the one git sees.
#
# The resolution is CWD-independent: the same checkout resolves the same way
# from its root and from any subdirectory, because the walk upwards stops at
# the first directory that has a `.git` — or that is a git dir.
#
# It fails LOUDLY. A layout this file does not understand is a refusal with a
# message on stderr, not a guess: a silent wrong answer is worse than no
# answer, because the wrong answer gets acted upon.
#
# THE VARIABLES IT SETS (absolute paths)
#
#   GIT_LAYOUT_ROOT             the checkout root — the work tree root
#   GIT_LAYOUT_GIT_DIR          the git dir: HEAD, objects, refs
#   GIT_LAYOUT_COMMON_DIR       the common dir: shared by every worktree
#   GIT_LAYOUT_SHARED_CONFIG    $GIT_LAYOUT_COMMON_DIR/config
#   GIT_LAYOUT_WORKTREE_CONFIG  $GIT_LAYOUT_GIT_DIR/config.worktree
#   GIT_LAYOUT_MAIN_ROOT        the directory that holds the common dir
#   GIT_LAYOUT_CANONICAL_ROOTS  the candidates for the canonical checkout
#   GIT_LAYOUT_ROOT_IS_GIT_DIR  true when the root IS the git dir itself
#   GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE
#                               true when the repository's MAIN entry is a
#                               work tree of its own, and not the bare
#                               repository's own main entry
#   GIT_LAYOUT_PRIMARY_WORKTREE_ROOT
#                               the root of the PRIMARY worktree, when the
#                               primary is an ordinary checkout; empty when the
#                               primary is the bare repository's own main entry
#   GIT_LAYOUT_LEGACY_HOOKS_PATHS
#                               the core.hooksPath values the old installation
#                               wrote — the ones a migration has to recognise
#
# Two of them are the ones a reader is most likely to get wrong:
#
#   - GIT_LAYOUT_ROOT_IS_GIT_DIR is true for the bare repository's own main
#     entry (the directory IS the repository) and false for an ordinary
#     checkout, whose `.git` is a directory that belongs to a repository which
#     HAS a work tree. The two look alike from the outside — in both, the
#     git dir is the common dir — and the difference decides whether the
#     repository's bare flag may be touched.
#
#   - GIT_LAYOUT_MAIN_ROOT is the PARENT of the common dir. For the ordinary
#     layout (common dir = <checkout>/.git) it is the checkout itself; for a
#     separate git dir it is the directory that holds both. The canonical
#     checkout — the one place the repository's `.env` lives — is one of
#     GIT_LAYOUT_CANONICAL_ROOTS: the candidates, in the order they are
#     tried, because the common dir sits inside the canonical checkout
#     (…/checkout/.git), beside it (…/checkout.git) or, for the bare
#     repository's own main entry, in it.
#
#   - GIT_LAYOUT_PRIMARY_WORKTREE_ROOT is the root of the work tree the
#     repository was cloned into — the one a linked worktree's own config
#     files do NOT cover. Its per-worktree config file is the common dir's
#     own `config.worktree`, which is the same file the bare repository's own
#     main entry would use. Writing `core.bare = false` there is what a
#     broken ordinary checkout needs, and what would UN-BARE a bare
#     repository. The two are told apart by
#     GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE — which asks where the caller stands,
#     what the shared config says, and how the repository was created — and
#     the root itself is empty when it cannot be found, which is not the same
#     thing as the main entry being a bare repository.
#
#   - GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE is decided by the SHAPE of the tree
#     first: the main entry is a work tree if some directory's own `.git`
#     entry names the common dir. A bare repository that stands on its own
#     has no such directory, so it is told from a checkout without asking a
#     config value — and a setting an operator can change (reflogs on in a
#     bare repository) cannot turn a bare repository into a checkout.
#
# HOW IT IS CALLED
#
# Sourcing the file resolves the layout of the current directory and leaves
# the variables above set. A layout this file does not understand ends the
# shell with a message on stderr and a non-zero exit — a refusal, never a
# guess.
#
# A caller that wants to REPORT the refusal itself (scripts/doctor.sh prints
# it as a broken invariant) sets GIT_LAYOUT_DEFER=1 before sourcing: the file
# then only defines git_layout_resolve, and the caller calls it and decides
# what to do with the failure.
#
# The callers find this file next to themselves, in the checkout they live in
# (config/git-layout.sh). GIT_LAYOUT_HELPER names it when the checkout does
# not carry it — a checkout whose `config` is a FILE (the bare repository's
# own main entry) has no config DIRECTORY to put it in.
#
# See docs/decisions/2026-10-23-the-bare-flag-lives-in-the-worktree-config.md
# See docs/decisions/2026-10-23-the-checkout-has-a-doctor-and-a-gate.md

# git_layout_looks_like_git_dir <dir> — whether the directory IS a git dir.
#
# A git dir holds HEAD, objects/ and refs/. A linked worktree's own git dir
# does not (its objects live in the common dir), so this tells the two apart:
# the first is the repository, the second is one worktree's share of it.
git_layout_looks_like_git_dir() {
    [[ -f "$1/HEAD" && -d "$1/objects" && -d "$1/refs" ]]
}

# git_layout_at_ceiling <dir> — whether the upward walk must stop here.
#
# Git's own ceiling (GIT_CEILING_DIRECTORIES, a colon-separated list) is
# honoured, so that this resolution stops where Git's would: the repository
# found above the ceiling is another one, and resolving it would be an answer
# to a question nobody asked.
git_layout_at_ceiling() {
    local dir="$1" ceiling
    [[ -n "${GIT_CEILING_DIRECTORIES:-}" ]] || return 1
    local -a ceilings=()
    IFS=':' read -ra ceilings <<< "$GIT_CEILING_DIRECTORIES"
    for ceiling in "${ceilings[@]}"; do
        [[ -n "$ceiling" ]] || continue
        [[ "$dir" == "$ceiling" ]] && return 0
    done
    return 1
}

# git_layout_config_value <config file> <section.key> — the value of a key in
# a git config file, read with git's OWN parser.
#
# `git config --file` reads the FILE and nothing else: it resolves no
# repository, reads no global and no system config, and works in a checkout
# that git considers bare — the checkout this file exists for. So the value
# is the one git itself would use: the LAST value of a repeated key, and a
# key written without a value is the boolean true.
#
# It prints the value and returns 0; it returns 1 when the key is not set.
git_layout_config_value() {
    local file="$1" key="$2"
    [[ -f "$file" ]] || return 1
    git config --file "$file" --get "$key" 2>/dev/null
}

# git_layout_config_bool <config file> <section.key> — the value of a boolean
# key, as git reads it: "true" or "false".
#
# The type is git's own conversion, so a key written without a value ("[core]
# bare" on a line of its own) is the boolean true, and "yes", "on" and "1"
# are true as well. It returns 1 when the key is not set at all, and a value
# git cannot read as a boolean is a refusal (git's own error code) — not a
# guess.
git_layout_config_bool() {
    local file="$1" key="$2"
    [[ -f "$file" ]] || return 1
    git config --file "$file" --type=bool --get "$key" 2>/dev/null
}

# git_layout_config_bool_state <config file> <section.key> — the state of a
# boolean key, told apart: "true", "false", "unset" or "invalid".
#
# The four states are four different facts, and a reader that folds them
# together decides about a repository that does not exist as far as Git is
# concerned:
#
#   - "true" and "false" are answers, read with Git's own conversion;
#   - "unset" is silence — the key is not in the file at all;
#   - "invalid" is a broken repository: Git itself refuses to start in one
#     ("fatal: bad boolean config value"), so a tool that guesses there makes
#     a decision Git would refuse to make.
git_layout_config_bool_state() {
    local file="$1" key="$2" value rc
    if [[ ! -f "$file" ]]; then
        printf 'unset\n'
        return 0
    fi
    value="$(git config --file "$file" --type=bool --get "$key" 2>/dev/null)" && rc=0 || rc=$?
    case "$rc" in
        0) printf '%s\n' "$value" ;;
        1) printf 'unset\n' ;;
        *) printf 'invalid\n' ;;
    esac
}

# git_layout_config_bool_reason <config file> <section.key> — git's own words
# about the value it could not read.
#
# The reason is asked of git instead of being guessed here: git names the
# value in its own words ("bad boolean config value 'bogus' for
# 'extensions.worktreeconfig'"), and the operator has to fix that value by
# hand — a paraphrase of it would send them looking in the wrong place.
#
# The read is PER KEY, and the reason names that key's own value: `git
# config --file <path> --type=bool --get <key>` converts only the key that was
# asked for, so a broken boolean in ANOTHER key of the same file does not hide
# this one (measured on git 2.56).
#
# The `--file` form is used for THREE reasons, and none of them is that Git
# would refuse more than it does: it resolves NO repository, so it works in a
# checkout Git already considers bare — the checkout this migration exists
# for; it reads NO global and NO system config, which are none of this
# tooling's business; and it reads EXACTLY ONE file, the file the migration
# writes into. The price of that narrow scope is named in the ADR: a boolean
# key that the migration does not read, and that Git cannot read either, is a
# repository Git itself refuses to start in, and the migration does not
# diagnose it.
#
# Git lowercases the key in its message; the switch is spelled the way this
# repository spells it, so the message says the same thing in the same words
# as the rest of the tooling.
git_layout_config_bool_reason() {
    local file="$1" key="$2" reason=""
    [[ -f "$file" ]] || return 0
    reason="$(git config --file "$file" --type=bool --get "$key" 2>&1 >/dev/null || true)"
    reason="${reason#fatal: }"
    reason="${reason//extensions.worktreeconfig/extensions.worktreeConfig}"
    printf '%s\n' "$reason"
}

# git_layout_config_reflogs_state <config file> — whether the config records
# reflogs: "recorded", "not-recorded", "unset" or "invalid".
#
# `core.logallrefupdates` is a boolean for Git, with the ONE exception Git
# itself makes: the value "always". Git compares that string itself, so a
# repository configured with it works — while `git config --type=bool`
# refuses the very same file with "bad boolean config value". A reader that
# uses the boolean converter alone turns a repository that records reflogs
# into one that records none, and that is the difference between repairing a
# checkout and leaving a bare repository alone.
#
# A value Git cannot read at all is "invalid", never "unset": Git refuses to
# start in such a repository, and so does this helper.
git_layout_config_reflogs_state() {
    local file="$1" key="core.logallrefupdates" state raw
    state="$(git_layout_config_bool_state "$file" "$key")"
    case "$state" in
        true)
            printf 'recorded\n'
            return 0
            ;;
        false)
            printf 'not-recorded\n'
            return 0
            ;;
        unset)
            printf 'unset\n'
            return 0
            ;;
    esac
    # The conversion refused the value. Git has exactly one string it accepts
    # here besides the booleans, and it compares it itself.
    raw="$(git config --file "$file" --get "$key" 2>/dev/null || true)"
    if [[ "$raw" == "always" ]]; then
        printf 'recorded\n'
        return 0
    fi
    printf 'invalid\n'
}

# git_layout_worktree_config_files — the per-worktree config files of this
# repository, one for every worktree: the PRIMARY one's (the common dir's own
# `config.worktree`) and every LINKED worktree's.
#
# The list is what the migration writes into, so it is also what it has to
# read before it writes: a file the migration does not touch is a file it
# does not get to break either.
git_layout_worktree_config_files() {
    local linked_git_dir
    if [[ -f "$GIT_LAYOUT_COMMON_DIR/config.worktree" ]]; then
        printf '%s\n' "$GIT_LAYOUT_COMMON_DIR/config.worktree"
    fi
    for linked_git_dir in "$GIT_LAYOUT_COMMON_DIR"/worktrees/*; do
        [[ -d "$linked_git_dir" ]] || continue
        [[ -f "$linked_git_dir/config.worktree" ]] || continue
        printf '%s\n' "$linked_git_dir/config.worktree"
    done
}

# git_layout_config_unreadable_boolean <config file> — the first boolean key
# in the file that Git cannot read, in Git's own words about the value.
#
# The keys asked for are the ones this tooling READS or WRITES: `core.bare`,
# `core.logallrefupdates` and `extensions.worktreeConfig`. A key nobody acts
# on is not read here — the price of that narrow scope is named in the ADR.
#
# `core.logallrefupdates` is asked through the reflog reader and not through
# the boolean converter: Git itself accepts "always" in that key, so a file
# that holds it is a file Git can read, and a reader that used the converter
# alone would call a working repository broken.
git_layout_config_unreadable_boolean() {
    local file="$1" key state reason
    [[ -f "$file" ]] || return 0
    for key in core.bare core.logallrefupdates extensions.worktreeConfig; do
        if [[ "$key" == "core.logallrefupdates" ]]; then
            state="$(git_layout_config_reflogs_state "$file")"
        else
            state="$(git_layout_config_bool_state "$file" "$key")"
        fi
        [[ "$state" == "invalid" ]] || continue
        reason="$(git_layout_config_bool_reason "$file" "$key")"
        printf '%s\n' "$reason"
        return 0
    done
    return 0
}

# git_layout_unset_config_key <config file> <section.key> — remove a key from
# a config file, or report that it is still there.
#
# `git config --unset-all` answers 5 when the key is not in the file at all —
# that is the state the migration wants, so it is a success. Every other
# failure is a refusal to write (a file that cannot be locked, a directory
# that cannot be written), and then the value stays where it was.
#
# So the result is checked, and not only the exit code: the key is read back
# afterwards. A migration that reports success while the old absolute
# hooksPath is still in the shared config leaves every worktree of the
# repository running another checkout's hooks — and the gate rejects every
# absolute shared hooksPath.
git_layout_unset_config_key() {
    local file="$1" key="$2" rc=0 remaining
    [[ -f "$file" ]] || return 0
    git config --file "$file" --unset-all "$key" 2>/dev/null || rc=$?
    if [[ "$rc" != "0" && "$rc" != "5" ]]; then
        return 1
    fi
    remaining="$(git config --file "$file" --get "$key" 2>/dev/null || true)"
    [[ -z "$remaining" ]] || return 1
    return 0
}

# git_layout_restore_hooks_path <file> <value> — put a removed hooks path back.
#
# The migration removes the obsolete `core.hooksPath` BEFORE it turns the
# repo-wide switch on, because that path is what runs the hooks until the
# switch is on: git runs the configured hook first and the hook in the
# hooks directory last (git-hook(1), git 2.54+), so a checkout that keeps
# both runs its hooks TWICE.
#
# So the switch is the last write — and a switch that cannot be written has
# to put the removed path back. A checkout whose old hooks are gone and
# whose new hooks are invisible runs NO hooks at all, which is worse than
# running them twice.
#
# The restore is CHECKED: a file that refuses the write leaves the checkout
# without hooks, and the caller has to say so.
git_layout_restore_hooks_path() {
    local file="$1" value="$2"
    [[ -n "$value" ]] || return 0
    git config --file "$file" core.hooksPath "$value"
}

# git_layout_rollback_hooks_paths <local file> <local value> <shared file> <shared value>
#
# Put back the hooks paths the migration removed, when the switch could not
# be written. The values are the ones that were READ before the removal; an
# empty value means "nothing was taken away here", so the file is not
# written at all.
#
# The rollback exists because the switch is the LAST write, and the removals
# come before it: a switch that cannot be written would otherwise leave the
# checkout with no hooks at all — the old ones gone, the new ones invisible
# until the switch is on. The rollback puts the state back the way it was.
#
# The restore is CHECKED: a file that refuses the write leaves the checkout
# without hooks, and the caller has to say so.
git_layout_rollback_hooks_paths() {
    local local_file="$1" local_value="$2" shared_file="$3" shared_value="$4" rc=0
    if [[ -n "$local_value" ]]; then
        git_layout_restore_hooks_path "$local_file" "$local_value" || rc=1
    fi
    if [[ -n "$shared_value" ]]; then
        git_layout_restore_hooks_path "$shared_file" "$shared_value" || rc=1
    fi
    return "$rc"
}

# The hook entries the migration manages.
#
# The same four entries in every worktree, under the same names. The name
# carries the event, and the `event` key says what the entry is FOR — a
# config hook is told its event by the key, not by its name.
GIT_LAYOUT_MANAGED_HOOK_NAMES=(hk-pre-commit hk-post-checkout hk-post-merge hk-pre-push)

# git_layout_snapshot_managed_hooks <config file>
#
# Records the current values of the managed hook entries.
#
# The snapshot is what makes the hook entries reversible. The migration writes
# them into the worktree's own config, and a migration that fails afterwards
# has to leave that config the way it found it: the entries that were not there
# before have to go, and the ones that were there have to come back with the
# values they had.
#
# A hook key can hold SEVERAL values: git documents `hook.<name>.event` as a
# multi-valued key, and a checkout that registered the same hook for two events
# holds two values. So the snapshot keeps ALL of them, in order — `git config
# --get` returns only the LAST value of a multi-valued key, and reading only
# that one would silently drop the other registrations when the snapshot is
# restored.
#
# The snapshot lives in two arrays:
#   GIT_LAYOUT_CONFIG_SNAPSHOT        one record per key:
#                                    "key<TAB>offset<TAB>count", and offset -1
#                                    for a key that is not in the file at all
#   GIT_LAYOUT_CONFIG_SNAPSHOT_VALUES the values, one per line, in order
#
# The values are kept apart from the records because a config value can hold
# anything a line of text can hold — a tab included — and a separator would
# not survive it.
#
# A key that is not in the file is recorded as such, and not as an empty
# value: an empty value is a value, and `hook.<name>.command =` is not the
# same thing as no `hook.<name>.command` at all.
#
# A file that cannot be read stops the snapshot: the migration writes nothing
# it cannot take back.
git_layout_snapshot_managed_hooks() {
    local config_file="$1" name key rc=0
    local -a values
    GIT_LAYOUT_CONFIG_SNAPSHOT=()
    GIT_LAYOUT_CONFIG_SNAPSHOT_VALUES=()
    for name in "${GIT_LAYOUT_MANAGED_HOOK_NAMES[@]}"; do
        for key in "hook.${name}.command" "hook.${name}.event"; do
            rc=0
            git config --file "$config_file" --get-all "$key" >/dev/null 2>&1 || rc=$?
            if [[ "$rc" == "1" ]]; then
                # The key is not in the file at all.
                GIT_LAYOUT_CONFIG_SNAPSHOT+=("${key}"$'\t-1'$'\t0')
                rc=0
                continue
            fi
            if [[ "$rc" != "0" ]]; then
                return 1
            fi
            values=()
            mapfile -t values < <(git config --file "$config_file" --get-all "$key" 2>/dev/null)
            GIT_LAYOUT_CONFIG_SNAPSHOT+=(
                "${key}"$'\t'"${#GIT_LAYOUT_CONFIG_SNAPSHOT_VALUES[@]}"$'\t'"${#values[@]}"
            )
            GIT_LAYOUT_CONFIG_SNAPSHOT_VALUES+=("${values[@]}")
        done
    done
    return 0
}

# git_layout_config_restore_snapshot <config file>
#
# Puts the recorded keys back: a key that was not in the file is removed, a
# key that was in it is written back with ALL of its values, in the order it
# had them.
#
# The removal of a key that is not there answers 5 ("you try to unset an
# option which does not exist") — that is the state the snapshot wants, so it
# is a success. Treating it as a failure would report a checkout without hooks
# over a rollback that did exactly what it was asked to do.
#
# The result is CHECKED, and not only the exit codes: every key is read back
# afterwards, and a key that does not hold the recorded values again is a
# failure. The caller has to be able to say that the checkout was NOT put back
# the way it was found.
git_layout_config_restore_snapshot() {
    local config_file="$1" record key offset count index value rc=0 unset_rc
    local -a actual
    for record in "${GIT_LAYOUT_CONFIG_SNAPSHOT[@]}"; do
        key="${record%%$'\t'*}"
        offset="${record#*$'\t'}"
        offset="${offset%%$'\t'*}"
        count="${record##*$'\t'}"
        if [[ "$offset" == "-1" ]]; then
            unset_rc=0
            git config --file "$config_file" --unset-all "$key" >/dev/null 2>&1 || unset_rc=$?
            if [[ "$unset_rc" != "0" && "$unset_rc" != "5" ]]; then
                rc=1
                continue
            fi
            actual=()
            mapfile -t actual < <(git config --file "$config_file" --get-all "$key" 2>/dev/null)
            [[ "${#actual[@]}" -eq 0 ]] || rc=1
            continue
        fi
        index=0
        while [[ "$index" -lt "$count" ]]; do
            value="${GIT_LAYOUT_CONFIG_SNAPSHOT_VALUES[$((offset + index))]}"
            if [[ "$index" == "0" ]]; then
                git config --file "$config_file" --replace-all "$key" "$value" >/dev/null 2>&1 || rc=1
            else
                git config --file "$config_file" --add "$key" "$value" >/dev/null 2>&1 || rc=1
            fi
            index=$((index + 1))
        done
        actual=()
        mapfile -t actual < <(git config --file "$config_file" --get-all "$key" 2>/dev/null)
        if [[ "${#actual[@]}" -ne "$count" ]]; then
            rc=1
            continue
        fi
        index=0
        while [[ "$index" -lt "$count" ]]; do
            [[ "${actual[$index]}" == "${GIT_LAYOUT_CONFIG_SNAPSHOT_VALUES[$((offset + index))]}" ]] || rc=1
            index=$((index + 1))
        done
    done
    return "$rc"
}

# git_layout_rollback_migration <worktree config> <local file> <local value> <shared file> <shared value>
#
# Puts the migration back the way it found the checkout: the hook entries
# FIRST, then the hooks paths.
#
# The order matters. The entries go back before the paths, because a checkout
# that has BOTH the old hooks path and the new entries runs its hooks TWICE
# (git-hook(1), git 2.54+) — a rollback that put the paths back first would
# leave exactly the state the migration exists to remove.
#
# And the paths are put back ONLY when the entries really are back. A checkout
# whose entries could not be restored and whose old hooks path is back runs
# its hook twice for as long as the old path is there — so the paths stay
# away, the checkout runs no hooks, and the caller says so.
#
# The result says WHICH half failed:
#   0  everything was put back
#   1  the entries were put back, the hooks paths could not be
#   2  the entries could not be put back — the hooks paths stay away
#
# The result is checked: a file that refuses the write leaves the checkout
# without hooks, and the caller has to say so.
git_layout_rollback_migration() {
    local worktree_config="$1" local_file="$2" local_value="$3" shared_file="$4" shared_value="$5" rc=0
    if ! git_layout_config_restore_snapshot "$worktree_config"; then
        return 2
    fi
    git_layout_rollback_hooks_paths "$local_file" "$local_value" "$shared_file" "$shared_value" || rc=1
    return "$rc"
}

# git_layout_git_dir_of <root> — the git dir the checkout at <root> uses.
#
# An ordinary checkout's `.git` is a directory that IS its git dir; a checkout
# with a separate git dir has a `.git` FILE that names it. A directory with no
# `.git` at all names none — that is the bare repository's own main entry.
git_layout_git_dir_of() {
    local root="$1" entry line
    entry="$root/.git"
    if [[ -d "$entry" ]]; then
        (cd "$entry" 2>/dev/null && pwd) || return 1
    elif [[ -f "$entry" ]]; then
        line="$(sed -n 's/^gitdir: //p' "$entry")"
        [[ -n "$line" ]] || return 1
        [[ "$line" != /* ]] && line="$root/$line"
        (cd "$line" 2>/dev/null && pwd) || return 1
    else
        return 1
    fi
}

# git_layout_resolve [start_dir] — resolve the layout, or refuse.
#
# The checkout is the one that CONTAINS start_dir (the current directory by
# default): the walk upwards stops at the first directory that has a `.git`
# entry, or that is a git dir. So the same checkout resolves the same way
# from its root and from any subdirectory.
#
# Returns 0 and sets the variables above, or prints the reason on stderr and
# returns 1.
git_layout_resolve() {
    local start="${1:-$PWD}"
    local dir entry gitdir_line relative_common common_base common_parent
    local candidate resolved bare_state bare_reason reflogs_state reflogs_reason main_work_tree_root
    local switch_state switch_reason worktree_config_file worktree_config_reason

    GIT_LAYOUT_ROOT=""
    GIT_LAYOUT_GIT_DIR=""
    GIT_LAYOUT_COMMON_DIR=""
    GIT_LAYOUT_SHARED_CONFIG=""
    GIT_LAYOUT_WORKTREE_CONFIG=""
    GIT_LAYOUT_MAIN_ROOT=""
    GIT_LAYOUT_CANONICAL_ROOTS=()
    GIT_LAYOUT_ROOT_IS_GIT_DIR=false
    GIT_LAYOUT_PRIMARY_WORKTREE_ROOT=""
    GIT_LAYOUT_LEGACY_HOOKS_PATHS=()
    GIT_LAYOUT_WORKTREE_CONFIG_SWITCH=false
    GIT_LAYOUT_CONFIG_SNAPSHOT=()
    GIT_LAYOUT_CONFIG_SNAPSHOT_VALUES=()

    if [[ ! -d "$start" ]]; then
        echo "ERROR: $start is not a directory" >&2
        return 1
    fi
    dir="$(cd "$start" 2>/dev/null && pwd)" || {
        echo "ERROR: cannot enter $start" >&2
        return 1
    }

    # ── The checkout root ───────────────────────────────────────────────────
    while :; do
        git_layout_at_ceiling "$dir" && break
        if [[ -e "$dir/.git" ]]; then
            GIT_LAYOUT_ROOT="$dir"
            break
        fi
        if git_layout_looks_like_git_dir "$dir"; then
            GIT_LAYOUT_ROOT="$dir"
            GIT_LAYOUT_ROOT_IS_GIT_DIR=true
            break
        fi
        [[ "$dir" == "/" ]] && break
        dir="$(dirname "$dir")"
    done

    if [[ -z "$GIT_LAYOUT_ROOT" ]]; then
        echo "ERROR: no .git here, and no checkout above $start — this is not a git checkout" >&2
        return 1
    fi

    # ── The git dir ─────────────────────────────────────────────────────────
    if [[ "$GIT_LAYOUT_ROOT_IS_GIT_DIR" == "true" ]]; then
        # The bare repository's own main entry: the directory IS the git dir.
        GIT_LAYOUT_GIT_DIR="$GIT_LAYOUT_ROOT"
    else
        entry="$GIT_LAYOUT_ROOT/.git"
        # The readability of `.git` is checked here, because the tools that read
        # it report the permission failure in their own words — `sed: can't
        # read ...: Permission denied` — and the operator is left guessing
        # which of the many permissions in a repository is the wrong one.
        if [[ ! -r "$entry" ]]; then
            echo "ERROR: $entry is not readable — check its permissions and run this again" >&2
            return 1
        fi
        if [[ -f "$entry" ]]; then
            gitdir_line="$(sed -n 's/^gitdir: //p' "$entry")"
            if [[ -z "$gitdir_line" ]]; then
                echo "ERROR: $entry does not name a git directory" >&2
                return 1
            fi
            [[ "$gitdir_line" != /* ]] && gitdir_line="$GIT_LAYOUT_ROOT/$gitdir_line"
            if [[ ! -d "$gitdir_line" ]]; then
                echo "ERROR: $entry names a git dir that does not exist: $gitdir_line" >&2
                return 1
            fi
            GIT_LAYOUT_GIT_DIR="$(cd "$gitdir_line" && pwd)"
        elif [[ -d "$entry" ]]; then
            GIT_LAYOUT_GIT_DIR="$(cd "$entry" && pwd)"
        else
            echo "ERROR: no .git here — run this inside a git worktree" >&2
            return 1
        fi
    fi

    # ── The common dir ──────────────────────────────────────────────────────
    #
    # The common dir is where the shared config and every linked worktree's own
    # directory live; a linked worktree's git dir names it in `commondir`.
    GIT_LAYOUT_COMMON_DIR="$GIT_LAYOUT_GIT_DIR"
    if [[ -f "$GIT_LAYOUT_GIT_DIR/commondir" ]]; then
        relative_common="$(tr -d '[:space:]' < "$GIT_LAYOUT_GIT_DIR/commondir")"
        [[ "$relative_common" != /* ]] && relative_common="$GIT_LAYOUT_GIT_DIR/$relative_common"
        if [[ ! -d "$relative_common" ]]; then
            echo "ERROR: the common dir named by $GIT_LAYOUT_GIT_DIR/commondir does not exist" >&2
            return 1
        fi
        GIT_LAYOUT_COMMON_DIR="$(cd "$relative_common" && pwd)"
    fi

    # ── The two configs, and the canonical checkout ─────────────────────────
    GIT_LAYOUT_SHARED_CONFIG="$GIT_LAYOUT_COMMON_DIR/config"
    GIT_LAYOUT_WORKTREE_CONFIG="$GIT_LAYOUT_GIT_DIR/config.worktree"

    # ── The switch that makes the per-worktree config visible ───────────────
    #
    # `extensions.worktreeConfig` is repo-wide: it is the switch that makes
    # every per-worktree config visible to Git at all. A value Git cannot read
    # is NOT a switch that is off — it is a repository Git refuses to start in
    # ("fatal: bad boolean config value"), so a migration that reads it as
    # "off" writes into a repository that does not work, and the write it
    # cannot make (Git refuses that one too) comes after the writes it could.
    #
    # So the value is validated HERE, in the one place every implementation
    # reads it from, and the three implementations use the answer from here
    # instead of reading it again: three readers that each decide on their own
    # are three readers that can disagree.
    switch_state="$(git_layout_config_bool_state "$GIT_LAYOUT_SHARED_CONFIG" extensions.worktreeConfig)"
    if [[ "$switch_state" == "invalid" ]]; then
        # Git's own words: the value has to be fixed by hand, and the operator
        # is the only one who can decide what it should have been.
        switch_reason="$(git_layout_config_bool_reason "$GIT_LAYOUT_SHARED_CONFIG" extensions.worktreeConfig)"
        echo "ERROR: $GIT_LAYOUT_SHARED_CONFIG holds a value git cannot read${switch_reason:+: $switch_reason} — git refuses to start in this repository too, so nothing is written here; fix the value by hand and run this again" >&2
        return 1
    fi
    if [[ "$switch_state" == "true" ]]; then
        GIT_LAYOUT_WORKTREE_CONFIG_SWITCH=true
    else
        GIT_LAYOUT_WORKTREE_CONFIG_SWITCH=false
    fi

    common_base="$(basename "$GIT_LAYOUT_COMMON_DIR")"
    common_parent="$(cd "$(dirname "$GIT_LAYOUT_COMMON_DIR")" && pwd)"
    GIT_LAYOUT_MAIN_ROOT="$common_parent"
    GIT_LAYOUT_CANONICAL_ROOTS=("$common_parent")
    if [[ "$common_base" == *.git && "$common_base" != ".git" ]]; then
        GIT_LAYOUT_CANONICAL_ROOTS+=("${common_parent}/${common_base%.git}")
    fi
    if [[ "$GIT_LAYOUT_GIT_DIR" == "$GIT_LAYOUT_COMMON_DIR" ]]; then
        # This is the repository's own main entry, so this checkout IS the
        # canonical checkout.
        GIT_LAYOUT_CANONICAL_ROOTS+=("$GIT_LAYOUT_ROOT")
    fi

    # ── The main work tree, by the shape of the tree ─────────────────────────
    #
    # The repository's MAIN entry is a work tree if some DIRECTORY's own
    # `.git` entry names the common dir. That is a fact about the shape of
    # the tree, not about a setting: it is the same answer from the checkout
    # itself and from a linked worktree of it, and it needs no config value.
    #
    # A bare repository that stands on its own has NO such directory: the
    # common dir IS the repository directory, and the directory above it holds
    # no `.git` at all. So the shape of the tree tells a checkout from a bare
    # repository — which the reflog record alone cannot do, because reflogs
    # are a SETTING an operator can change: a bare repository whose operator
    # switched reflogs on records them like a checkout does, and a repair
    # based on that record alone writes `core.bare = false` into the bare
    # repository's own main entry, un-baring it for every worktree at once.
    #
    # The candidates are the checkout the caller stands in, the canonical
    # roots, and the work tree the shared config names (`core.worktree`,
    # which git writes for a checkout with a separate git dir). A candidate
    # counts only when its own `.git` entry resolves to the common dir.
    main_work_tree_root=""
    for candidate in "$GIT_LAYOUT_ROOT" "${GIT_LAYOUT_CANONICAL_ROOTS[@]}" \
        "$(git_layout_config_value "$GIT_LAYOUT_SHARED_CONFIG" core.worktree || true)"; do
        [[ -n "$candidate" && -d "$candidate" ]] || continue
        resolved="$(git_layout_git_dir_of "$candidate" || true)"
        if [[ -n "$resolved" && "$resolved" == "$GIT_LAYOUT_COMMON_DIR" ]]; then
            main_work_tree_root="$candidate"
            break
        fi
    done

    # ── The primary worktree ────────────────────────────────────────────────
    #
    # The primary worktree's own per-worktree config file is the COMMON dir's
    # `config.worktree` — the linked-worktree loop (`common dir/worktrees/*/`)
    # does not cover it, so a migration that prepares only the linked
    # worktrees leaves the primary reading the shared `core.bare`.
    #
    # That file is also where the bare repository's own main entry keeps its
    # settings, and a `core.bare = false` written there un-bares the
    # repository for every worktree at once. So the question is: is the
    # repository's MAIN entry an ordinary checkout, or is it the bare
    # repository's own main entry?
    #
    # Three kinds of evidence answer it, and they are asked in this order:
    #
    #   1. WHERE THE CALLER STANDS. A directory that holds HEAD, objects/ and
    #      refs/ IS the repository — the bare repository's own main entry, not
    #      a work tree of it.
    #
    #   2. THE SHAPE OF THE TREE. The main entry is a work tree if some
    #      directory's own `.git` entry names the common dir — the check
    #      above, in `main_work_tree_root`. A bare repository that stands on
    #      its own has no such directory, so it is told from a checkout
    #      without asking a config value.
    #
    #   3. WHAT THE SHARED CONFIG SAYS. A repository that does not claim to
    #      be bare has a work tree — that is git's own default, and the flag
    #      is read with git's own parser, so a repeated key means the last
    #      value, exactly as git reads it.
    #
    # When the shared config DOES claim the repository is bare, that claim is
    # either true (a bare repository) or corrupted (a checkout whose flag was
    # broken). The two are told apart by ONE record the repository keeps:
    # core.logallrefupdates.
    #
    # Git writes that key when it creates a repository WITH a work tree —
    # `git init`, `git clone` and `git init --separate-git-dir` all write it,
    # and they write it as the boolean true — and it does NOT write it for a
    # repository created without one: `git init --bare`, `git clone --bare`
    # and `git clone --mirror` leave the key out (measured on git 2.56). The
    # key is the repository's own record of what it was created as, and it
    # survives the corruption: a checkout whose `core.bare` was set to true by
    # hand still records `logallrefupdates = true`.
    #
    # The record is NECESSARY, but it is not sufficient on its own: it is a
    # SETTING, and an operator can switch reflogs on in a bare repository.
    # So the repair is made only where the record AND the shape of the tree
    # agree that there is a work tree.
    #
    # And where the record says there IS a work tree while the tree shows none
    # — a checkout created with a separate git dir has its primary work tree
    # somewhere else, and git records its path nowhere, so from a linked
    # worktree the main entry cannot be found — the main entry's status is
    # not "bare": it is UNKNOWN. So the migration refuses there: it writes
    # nothing and does not switch the repo-wide extension on. (See the
    # refusal below.)
    #
    # The VALUE is what is read, not the presence of the key:
    #
    #   - "true" — the repository records reflogs: it was created WITH a work
    #     tree, so the "bare" claim is a corrupted flag, and the migration
    #     repairs it — where the tree agrees that a work tree is there;
    #   - "always" — the same fact, in the one spelling Git itself compares
    #     outside the boolean set. It is a working repository (Git accepts
    #     the value), and `git config --type=bool` refuses to read it, so the
    #     raw value is what decides here;
    #   - "false", or the key absent — no record either way. Nothing is
    #     decided and nothing is written: a bare repository whose operator
    #     switched reflogs off says nothing about how it was created, and must
    #     not be read as a checkout;
    #   - a value Git cannot read at all — the record cannot be READ, and that
    #     is not the same as the record being absent. A decision made about a
    #     repository whose record cannot be read is a guess, and a guess made
    #     here is how a bare repository gets un-bared for every worktree at
    #     once. So this migration refuses as well and writes NOTHING.
    #
    # The BARE FLAG itself is validated the same way, and in EVERY layout: a
    # `core.bare` that Git cannot read makes the repository itself unusable
    # ("fatal: bad boolean config value"), so the layout of such a repository
    # is not decided here — not even in the bare repository's own main entry,
    # which holds the very file the migration is about to write into.
    #
    # Nothing else decides. In particular the INDEX does not: a bare
    # repository can have one — a `git add` run with a work tree points at
    # writes it — and a checkout that was initialized and never staged
    # anything has none. A migration that repairs on that evidence un-bares
    # a bare repository, and the write lands in the bare repository's own
    # main entry, where it affects every worktree at once.
    #
    # What the main entry IS is a property of the repository, but WHETHER IT
    # CAN BE SEEN is not: a linked worktree cannot see a primary work tree
    # that lives elsewhere, and a repository whose main entry cannot be seen
    # is a refusal, not an answer.
    GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE=true

    # The bare flag is validated FIRST, in every layout — not only in the
    # branch below. A `core.bare` that git cannot read makes the repository
    # itself unusable ("fatal: bad boolean config value"), and the layout of
    # a repository git refuses to start in is not something this helper
    # decides: it writes into that repository's config, and a decision made
    # about a broken repository lands in the main entry.
    bare_state="$(git_layout_config_bool_state "$GIT_LAYOUT_SHARED_CONFIG" core.bare)"
    if [[ "$bare_state" == "invalid" ]]; then
        # The value git cannot read is named by git itself: the read is per
        # key, so the value named is the `core.bare` this check asked for — and
        # it is the one that has to be fixed.
        bare_reason="$(git_layout_config_bool_reason "$GIT_LAYOUT_SHARED_CONFIG" core.bare)"
        echo "ERROR: $GIT_LAYOUT_SHARED_CONFIG holds a value git cannot read${bare_reason:+: $bare_reason} — git refuses to start in this repository too, so nothing is written here; fix the value by hand and run this again" >&2
        return 1
    fi

    # The REFLOG RECORD is validated in every layout too, and not only where
    # the bare flag is the discriminator: git reads `core.logallrefupdates`
    # itself whenever it writes a reflog, and a value it cannot read makes
    # those commands fail ("fatal: bad boolean config value", measured on git
    # 2.56: `git commit` in a worktree whose file holds it fails). A record
    # that cannot be read is a record that says nothing — and in a layout
    # where the record is not the discriminator it would have slipped past
    # unnoticed, so the migration would write into a repository git itself
    # refuses to work in.
    #
    # The value is read through the reflog reader, so `always` — the one
    # string git compares outside the boolean set, and a value git accepts —
    # is not refused.
    reflogs_state="$(git_layout_config_reflogs_state "$GIT_LAYOUT_SHARED_CONFIG")"
    if [[ "$reflogs_state" == "invalid" ]]; then
        reflogs_reason="$(git_layout_config_bool_reason "$GIT_LAYOUT_SHARED_CONFIG" core.logallrefupdates)"
        echo "ERROR: $GIT_LAYOUT_SHARED_CONFIG holds a value git cannot read${reflogs_reason:+: $reflogs_reason} — git reads this key itself when it writes a reflog, so nothing is written here; fix the value by hand and run this again" >&2
        return 1
    fi

    # ── The per-worktree configs ────────────────────────────────────────────
    #
    # Once the switch is on, git reads every worktree's OWN config file — and
    # it refuses to start in a worktree whose file holds a boolean it cannot
    # read ("fatal: bad boolean config value", measured on git 2.56: a
    # worktree whose `config.worktree` holds `core.logallrefupdates = bogus`
    # answers every command that reads that key with that fatal). Until the
    # switch is on, those files are INERT — so such a value is not a broken
    # repository yet: it is one the migration would BREAK, by switching the
    # repo-wide extension on.
    #
    # The migration writes `core.bare = false` into these files, and it does
    # not write into a file that holds a value git cannot read: the write
    # repairs the value it writes, but it cannot repair the OTHER booleans
    # in the same file, and such a file stays unreadable for git — so the
    # switch would be turned on over a worktree that breaks the moment it is.
    #
    # So the files are read BEFORE the first write, in the one place all
    # three implementations read them from, and a file that holds an
    # unreadable value stops the migration there: nothing is written, and the
    # switch stays off.
    while IFS= read -r worktree_config_file; do
        [[ -n "$worktree_config_file" ]] || continue
        worktree_config_reason="$(git_layout_config_unreadable_boolean "$worktree_config_file")"
        if [[ -n "$worktree_config_reason" ]]; then
            echo "ERROR: $worktree_config_file holds a value git cannot read${worktree_config_reason:+: $worktree_config_reason} — git reads this file in its worktree as soon as extensions.worktreeConfig is on and refuses to start there, so nothing is written here; fix the value by hand and run this again" >&2
            return 1
        fi
    done < <(git_layout_worktree_config_files)

    if [[ "$GIT_LAYOUT_ROOT_IS_GIT_DIR" == "true" ]]; then
        # The caller stands IN the repository: this is the bare repository's
        # own main entry — the repository, not a work tree of it.
        GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE=false
    elif [[ "$bare_state" == "true" ]]; then
        # The record was read and validated above — in every layout, not only
        # in this one — so what is left here is its VALUE, and "invalid" is
        # not among the values it can have any more.
        case "$reflogs_state" in
            recorded)
                # The repository records reflogs: it was created WITH a work
                # tree, so the "bare" claim is a corrupted flag — and the
                # tree has to agree that there IS a work tree. A bare
                # repository whose operator switched reflogs on records them
                # just like a checkout does, and it has no directory whose
                # `.git` names the common dir. Preparing it would write
                # `core.bare = false` into the bare repository's own main
                # entry, un-baring it for every worktree at once — and
                # nothing in the tree would notice.
                #
                # ── The main entry that cannot be identified from here ───────
                #
                # The repository records a work tree, and NO work tree of it is
                # visible from this directory. That is not the same as "this is
                # the bare repository's own main entry" — it is the SAME
                # situation in two layouts that cannot be told apart from a
                # linked worktree:
                #
                #   - the bare repository stands on its own, and this is a
                #     linked worktree of it — the main entry is the repository
                #     itself;
                #
                #   - the repository was created with a separate git dir
                #     (`git init --separate-git-dir`), and this is a linked
                #     worktree of it — the main entry is a CHECKOUT somewhere
                #     else, whose `.git` names the common dir.
                #
                # The second layout cannot be recognised from here, because git
                # records the checkout's path NOWHERE in the repository: git
                # 2.56 writes no `core.worktree` for `--separate-git-dir`, and
                # `git worktree list --porcelain` names the GIT DIR as the
                # main worktree in both layouts (measured on git 2.56). So "no
                # work tree is visible" does not tell the two apart.
                #
                # The write that would tell them apart is the destructive one:
                # `core.bare = false` into the common dir's `config.worktree` —
                # the primary's own config file, and the bare repository's own
                # main entry in the other layout. It repairs a checkout in one
                # reading and un-bares a repository in the other, so it is not
                # written on a guess.
                #
                # And the repo-wide switch is not switched on either: enabling
                # `extensions.worktreeConfig` while the primary's preparation
                # status is unknown is how a checkout is left reading a
                # `core.bare = true` it cannot work with.
                #
                # So this is a refusal, not a guess: nothing is written, and
                # the operator is told what to do — run the migration in the
                # repository's own main entry, where the main entry IS the
                # checkout the caller stands in (or the bare repository's own
                # directory), or fix `core.bare` by hand.
                if [[ -z "$main_work_tree_root" ]]; then
                    echo "ERROR: the main entry of this repository cannot be identified from here — $GIT_LAYOUT_SHARED_CONFIG claims the repository is bare and the repository records a work tree, but no work tree of it is visible from this directory, so the primary worktree's status is unknown; nothing is written here. Run this in the repository's own main entry — the checkout it was created in, or the bare repository's own directory — or fix core.bare by hand" >&2
                    return 1
                fi
                # The record AND the shape of the tree agree: the repository was
                # created WITH a work tree, and there IS one — so the "bare"
                # claim is a corrupted flag, and the migration repairs it.
                GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE=true
                ;;
            *)
                # The shared config claims the repository is bare, and its
                # record says nothing: the key is absent, or it is set to
                # `false` by hand. There is no record of a work tree, so
                # nothing is prepared for the main entry — writing here would
                # un-bare the repository for every worktree at once, and
                # nothing in the tree would notice.
                #
                # This is NOT the ambiguous case: a main entry that cannot be
                # identified is refused, and a record that cannot be READ is
                # refused too. What is left here is the one case that says
                # nothing at all — and nothing is left half-done by it.
                GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE=false
                ;;
        esac
    fi
    if [[ "$GIT_LAYOUT_MAIN_ENTRY_IS_WORK_TREE" == "true" ]]; then
        GIT_LAYOUT_PRIMARY_WORKTREE_ROOT="$main_work_tree_root"
    fi

    # ── The legacy hooks paths ──────────────────────────────────────────────
    #
    # Before the hooks became worktree config hooks, the installation wrote an
    # ABSOLUTE `core.hooksPath` into the SHARED config: the canonical
    # checkout's `.githooks`, or — when that directory did not hold the hooks
    # yet — its `.git/hooks`. The value was resolved to a real path, so it is
    # compared the same way here. A migration that only knows the checkout it
    # runs in does not recognise the canonical checkout's path, and the value
    # survives it — and the gate rejects EVERY absolute shared hooksPath.
    GIT_LAYOUT_LEGACY_HOOKS_PATHS=(".githooks")
    for candidate in "${GIT_LAYOUT_CANONICAL_ROOTS[@]}"; do
        GIT_LAYOUT_LEGACY_HOOKS_PATHS+=("$candidate/.githooks")
        GIT_LAYOUT_LEGACY_HOOKS_PATHS+=("$candidate/.git/hooks")
    done

    return 0
}

# Sourcing the file resolves the layout — unless the caller asked to handle
# the refusal itself.
if [[ "${GIT_LAYOUT_DEFER:-0}" != "1" ]]; then
    git_layout_resolve || exit 1
fi
