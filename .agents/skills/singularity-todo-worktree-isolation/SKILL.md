---
name: singularity-todo-worktree-isolation
description: Run a refactor in an isolated git worktree so the main checkout stays clean and parallel work is unaffected. Covers setup, branch naming, the per-PR commit flow, and cleanup. Use for any refactoring that touches many files, changes architecture, or needs a long series of PRs.
---

> **When to use:** Any refactoring that touches many files, changes architecture, or requires a long-running series of PRs. Keeps main checkout clean and allows parallel work.
>
> **`$MAIN_CHECKOUT`** below means the absolute path of your main clone. Set it once
> before running any snippet: `export MAIN_CHECKOUT="$(git rev-parse --show-toplevel)"`
> — run from the main checkout. It is a shell variable, so `cd $MAIN_CHECKOUT` and
> `cp $MAIN_CHECKOUT/...` both expand; a literal placeholder would not.

## Why Worktrees

Git worktrees let you work on multiple branches **simultaneously** in separate working directories, without `git stash` or uncommitted changes cluttering your main checkout.

**Key benefit:** Main checkout (`$MAIN_CHECKOUT`) stays clean and compilable at all times. Parallel feature work can continue there while you refactor in a worktree.

## Quick Reference

```bash
# Create a new worktree for Epic N
cd $MAIN_CHECKOUT
git worktree add -b refactor/techdebt-epic2 ~/work/singularity-todo-techdebt-epic2 main

# Verify isolation
git status  # main checkout: clean
cd ~/work/singularity-todo-techdebt-epic2 && git status  # branch: refactor/techdebt-epic2

# Push branch for PR
cd ~/work/singularity-todo-techdebt-epic2
git push -u origin refactor/techdebt-epic2

# Cleanup after merge
cd $MAIN_CHECKOUT
git worktree remove ~/work/singularity-todo-techdebt-epic2
git branch -d refactor/techdebt-epic2
```

## Important Constraints

### Shared `.git` directory

All worktrees **share the same `.git`** directory with the main checkout. This means:

1. **Pre-commit hooks run on the worktree's own files.** The hook resolves its root from Git (`git rev-parse --show-toplevel`), so it compiles the worktree, not the main checkout — a broken main checkout does not block worktree commits, and a broken worktree does not block the main checkout.

2. **A commit runs only the cheap staged checks.** The commit hook lints the staged files and nothing else (ADR `2026-12-15-the-commit-runs-only-cheap-staged-checks`): the set of modules a change must compile is Gradle's answer, not a Git diff's, so compilation happens in CI or on demand (`./gw`, `just tcheck`, `./check.sh`).

3. **Main checkout must be on `main`** — don't `git checkout` in the main directory while worktrees exist.

### Gradle cache boundaries

Gradle dependency caches and wrapper distributions are shared. The configuration-cache keystore inside a Gradle version's cache directory is worktree-private, because Gradle opens it under a lock and two worktrees that share one keystore break each other's build. `./gw` lays that out for you. Settings select `build-cache/` in the worktree root for task output restoration; the project `.gradle/` also holds its own task history and Configuration Cache.

### IDE integration

Open the worktree directory as a separate project in Android Studio: `File → Open → ~/work/singularity-todo-techdebt`. Each worktree is a fully independent project.

**Do NOT create symlinks** between worktrees or between worktree and main — this corrupts the git index.

## Per-Epic Branch Structure

Each epic gets its own branch and worktree:

```
main ($MAIN_CHECKOUT)
├── refactor/techdebt-epic1 (~/work/singularity-todo-techdebt) ✅ merged
├── refactor/techdebt-epic2 (~/work/singularity-todo-techdebt-epic2) ← current
└── refactor/techdebt-epic3 (~/work/singularity-todo-techdebt-epic3) ← future
```

Before starting Epic 2: merge Epic 1 into main, then create Epic 2 worktree from updated main.

## Git Hooks Path Convention

**Hooks live in `.githooks/` (version-controlled)**, not `.git/hooks/`. Every
worktree carries its own tracked copy, and Git is given the RELATIVE path
`.githooks`, which it resolves against the top level of the work tree the
command runs in. A worktree can therefore never run another checkout's hooks.

```
main/.githooks/         ← versioned copy, one per worktree
  pre-commit
  post-checkout
  pre-rebase

main/.git/hooks/        ← NOT versioned; managed by git
```

### Installing hooks

After cloning or creating a worktree, run:

```bash
just setup-hooks
```

It writes `core.hooksPath = .githooks` into this worktree's own config — which
needs `extensions.worktreeConfig`, switched on by the same script — and into
the shared config, which is what a worktree created later inherits. It
**verifies that the hooks it needs exist and are executable before pointing
`core.hooksPath` at anything** — pointing `core.hooksPath` at a missing
directory does not error; git silently runs no hooks at all (this was the
failure mode of the previous recipe, see
`docs/decisions/2026-09-28-setup-hooks-broken-githooks-path.md`).

The SSH keepalive (`core.sshCommand`) is written by the same script into the
shared config, and only when there is none: a configured value may carry a
different binary, a port or an identity.

`hk install` is **not** used: hk 1.23.0 cannot install hooks into a linked
worktree (there `.git` is a file, not a directory), and the repository's hooks
are plain scripts.

### Hooks behavior

| Hook | What | Where runs |
|---|---|---|
| `pre-commit` | ktlint over the staged Kotlin (blocking) + rumdl over the staged Markdown (advisory) | All contexts |
| `post-checkout` | Provision this worktree's private Gradle user home | All contexts |
| `pre-rebase` | Refuse a rebase onto a stale base or with unpushed commits | All contexts |

The commit does not compile and does not run tests: full runs belong in CI.

## Gradle wrapper in worktree

Worktrees share the parent's `.git` but have their own `gradle/wrapper/`. If `gradle-wrapper.jar` is missing in a new worktree:

```bash
cp $MAIN_CHECKOUT/gradle/wrapper/gradle-wrapper.jar \
   ~/work/singularity-todo-techdebt-epic2/gradle/wrapper/
```

## local.properties in worktree

Worktrees do **not** inherit `local.properties` from the main checkout — it is gitignored and per-directory. If the Android SDK is not found:

```
SDK location not found. Define location with sdk.dir in the local.properties file
```

Copy from the main project:

```bash
cp $MAIN_CHECKOUT/local.properties \
   ~/work/singularity-todo-techdebt-epic2/local.properties
```

Or create it manually:

```properties
sdk.dir=/path/to/Android/Sdk   # or omit — Android Studio writes it from ANDROID_HOME
```

## When NOT to use worktrees

- Quick hotfixes (1-2 file changes) — use main checkout
- Documentation-only changes — use main checkout
- When parallel work in main checkout is finished and can be committed cleanly
