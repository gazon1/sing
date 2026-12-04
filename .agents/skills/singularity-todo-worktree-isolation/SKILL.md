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

2. **A commit compiles before it is made.** Since 2026-10-23 the hook compiles in a worktree too (ADR `2026-10-23-the-commit-hook-compiles-in-a-worktree`): the compile is incremental, and a warm worktree pays seconds. A commit that does not compile does not happen — `git commit --no-verify` is the only way out, and it is a deliberate choice, not the default.

3. **Main checkout must be on `main`** — don't `git checkout` in the main directory while worktrees exist.

### Gradle caches are shared

`~/.gradle/caches` is shared by default — this is fine and desirable. No special setup needed. The one exception is the configuration-cache keystore inside a Gradle version's cache directory: it is worktree-private, because Gradle opens it under a lock and two worktrees that share one keystore break each other's build. `./gw` lays that out for you.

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

## Git Hooks Convention

**Hooks live in `.githooks/` (version-controlled)** and are installed as Git config hooks in each worktree's own `config.worktree` (`hook.hk-*.command` + `hook.hk-*.event`, with `extensions.worktreeConfig=true`). This keeps hook installation worktree-scoped and repo-local: no shared absolute `core.hooksPath`, no global git config.

```
.githooks/              ← versioned hook scripts
  pre-commit            ← hk pipeline
  pre-push              ← specialized pushed-ref verdict
  post-checkout         ← lifecycle tasks
  post-merge            ← lifecycle tasks

.git/config.worktree    ← per-worktree hook installation (not shared)
```

### Installing hooks

After cloning or creating a worktree, run:

```bash
just setup-hooks
```

It enables `extensions.worktreeConfig`, writes the required hook commands into this worktree's `config.worktree`, and removes the obsolete shared `core.hooksPath=.githooks` when present. Hook commands run from the worktree root and point at that checkout's `.githooks/` scripts. A missing hook installation is silent in git; `python3 scripts/check-hooks-path.py` and `scripts/doctor.sh` diagnose it.

### Hooks behavior

| Hook | What | Where runs |
|---|---|---|
| `pre-commit` | detekt over the changed files + the compile of the modules the change touches | All contexts |
| `pre-push` | Full fast test suite + detekt | All contexts |
| `post-checkout` | Clean stale build/classes dirs | All contexts |

Pre-commit in worktrees is intentionally lightweight (compile-only). Full test runs belong in CI.

The compile follows the change: the module set comes from the module graph
(`scripts/changed-modules.py`), so a change to a gate script or a document
compiles nothing, and a change in a module compiles that module — the modules
that compile against it are the change's REACH, and the reach is judged by the
pre-push verdict and by CI (ADR
`2026-10-23-the-commit-compiles-what-the-change-reaches`).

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
