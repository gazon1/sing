---
title: The gate reads the commands a script spells out
status: accepted
date: 2026-12-05
tags: [tooling, gates, git]
---

# The gate reads the commands a script spells out

## Context

`scripts/check-git-environment.py` holds two rules: a script that reads a tree
that is not its own checkout must neutralise the variables git exports to a
hook, and a script that writes a git config value must name the file it writes
into.

The second rule reads the git commands of a Python script out of its
`subprocess` calls — a call whose first argument is a literal list. That is
enough for a script that calls `subprocess.run` itself, and not enough for a
script that hands its command to a runner of its own: the seam hides the call,
and with it every command the script wrote down.

The shell→Python migrations of #3370 turned a number of scripts into exactly
that shape. `scripts/ci/detekt-auto-fix.py` and `scripts/setup-worktree.py`
run their git commands through a helper of their own, so the rule stopped
seeing them. The gate did not report a violation: it reported nothing at all,
and its own guard ("a rule that finds nothing proves nothing") noticed that
the second rule had found no write anywhere in the repository.

The migrations also dropped something the shell versions carried: the
`# git-config-shared:` marker that declares a deliberate write into the
shared config. `detekt-auto-fix.sh` wrote the bot identity into the shared
config of a throwaway CI clone and said so, next to each write. The Python
version wrote the same values and said nothing — so the write was both
undeclared and invisible.

## Idea

A command the script spells out is a command the gate can read, whatever runs
it. The seam is an implementation detail of the caller; the command is the
thing the rule is about.

## Decision

- **The config-write rule reads spelled-out commands.** A list literal whose
  first element is `git` is a git command, wherever it sits in a Python file
  and whatever function ends up running it. The command is reported on the
  line of the call that runs it, so a marker comment above that call is read.
- **The tree-read rule does not.** It needs the tree the command reads, and a
  spelled-out command names none: the `cwd` belongs to the call, not to the
  command. Reading it there would judge scripts by a parameter that names
  their own checkout — `root` in `lint-autofix.py` is that script's own
  root, and the rule is conservative on purpose about a name the caller
  chose.
- **A deliberate shared write is declared again.** The marker lives next to
  the write it excuses, in the script that does the write, and the two writes
  the detekt job makes carry it once more.

## Rationale

- **A blind rule is worse than no rule.** The gate was green about a
  repository that made shared config writes it could not see. The guard that
  was supposed to catch exactly this fired on the wrong rule: the tree rule
  still found sites, the config rule found none.
- **The command is the fact; the call is a detail.** `['git', 'config', key,
  value]` says what the command does. Reading it does not need to know which
  function runs it, and a rule that stops at the seam stops at the wrong
  place.
- **The tree rule stays where it was.** It is a rule about the ENVIRONMENT a
  command inherits, and the environment belongs to the call. Widening it would
  have turned three scripts that run git in their own checkout into violations
  — a false reading of `root` as a foreign tree.
- **The marker was not decoration.** It was the only escape the rule has, and
  it is read where it sits. A migration that drops it drops a declaration.

## Consequences

- **The rule sees the writes again.** Five config writes are visible in the
  repository: three name their destination with `--file`, two are shared
  writes that declare themselves.
- **The migrations are what made this necessary.** Every script that hides its
  commands behind a seam hides them from the gate; that is the price of the
  seam, and the price is now paid by the gate instead of by the rule.
- **A new seam is a new blind spot.** The gate reads commands, not calls; a
  script that builds its command at run time is invisible to it, as before.

## Links

- Issue #3370 — the deferred migrations that exposed the blind spot
- `scripts/check-git-environment.py` — the gate
- `scripts/tests/test_check_git_environment.py` — the rule's tests
- `docs/decisions/2026-12-04-the-shell-surface-has-a-disposition.md` — the
  shell-surface disposition this follows
