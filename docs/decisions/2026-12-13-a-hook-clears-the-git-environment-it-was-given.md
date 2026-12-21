---
title: "A hook clears the whole git environment it was given, and the pushed objects are the caller's"
date: 2026-12-13
status: accepted
tags: [gates, tooling, hooks]
---

# A hook clears the whole git environment it was given, and the pushed objects are the caller's

## Context

`sgate.gatekit.gitenv` owns the answer to "which Git variables must a command
inside a tree not inherit". It answered with four names — `GIT_DIR`,
`GIT_WORK_TREE`, `GIT_INDEX_FILE`, `GIT_COMMON_DIR` — and the ADR of
2026-10-23 explains why: a fixture that creates a repository inside a hook
inherits them, and every git command it runs then means somebody else's
repository. On that day a fixture committed a 12124-file deletion into the
developer's repository.

The answer was, however, applied to only some of the hooks. `pre-commit`,
`post-checkout`, `post-merge` and `pre-push` cleared the names before their
first child git call; `pre-rebase` and `singularity-adr` did not. The
`pre-rebase` hook reads the divergence of two refs, and the ADR wrapper
resolves the root of the repository with `git rev-parse --show-toplevel` —
both answers are about the repository the inherited names point at, not about
the checkout the hook was started in. A rebase guard that judges somebody
else's `main` is not a guard, and an ADR wrapper that rebuilds the ADR-CLI in
another tree is not a wrapper.

The four names were also not the whole environment. Git names three more:
the object directory, the alternates beside it, and the quarantine a
server-side hook writes into. They say where the objects *are*, not which
repository they belong to — and the difference matters to the pre-push hook,
whose verdict reads the commits that are being pushed. A caller that keeps
its objects in a scratch store, or a server that keeps them in a quarantine,
meant it; the verdict has to see them.

## Idea

Two questions, two answers. The names that say *which repository* must never
reach a child git command, in any hook, and the clearing must happen before
the first one. The names that say *where the objects are* belong to the caller
that set them, and the one hook that judges the tree being pushed keeps them.

## Decision

1. **The canon has two groups.** `INHERITED_FROM_HOOK` names the repository
   and the state of it — the git directory, the work tree, the common
   directory, the index. `INHERITED_OBJECT_STORE` names the store of the
   objects — the object directory, the alternates, the quarantine.

2. **Every hook clears the first group before its first child git call.** The
   bash hooks read the answer from the canon (`gitenv.py --shell`) and unset
   both groups; the Python hooks call `scrub_environment()`. A hook that
   cannot read the answer does not run: it says so and stops, because a guard
   that reads the wrong repository is worse than no guard.

3. **The pre-push hook keeps the object store.** The verdict judges the tree
   that is being pushed, and the objects of the commits being pushed live in
   the store the caller named. The hook scrubs with
   `keep=INHERITED_OBJECT_STORE`, and the steps it runs build their
   environment with the same exception. This is the one place the exception
   appears, and the canon owns the names it names.

4. **A fixture owns its objects.** `sandbox_env()` — the environment of a
   fixture that builds a repository of its own — drops the object store as
   well: the store of the tree the fixture was started in is not the
   fixture's.

5. **The variables that are the person's are nobody's to remove.** The
   identity (`GIT_AUTHOR_*`, `GIT_COMMITTER_*`), the editor (`GIT_EDITOR`),
   the pager (`GIT_PAGER`), the exec path (`GIT_EXEC_PATH`) and `GIT_PREFIX`
   stay: they are the person's configuration, and removing them changes how
   ordinary git behaves outside a hook.

## Rationale

**Why the two groups rather than one list.** A list cannot say "clear these
here and keep those there" — it can only say what to clear, and the one
place that needs an exception would carry a second copy of the names. Two
named groups in the canon let the pre-push hook ask for the exception by
name, and the answer stays in one file.

**Why the object store is not simply cleared everywhere.** The commits being
pushed are in the store the caller named. A verdict that looks for them in
the repository's own store finds nothing, and a push that is blocked because
the guard could not find the objects is a push that is blocked for a reason
that has nothing to do with the code.

**Why a hook that cannot clean the environment refuses to run.** The cleanup
is the belt to the fixtures' braces: it is what keeps a child git command
from writing into the repository the hook is about. A hook that runs without
it is a hook that may write into somebody else's tree, and it reports a
verdict about that tree while saying nothing about the tree in front of the
user.

## Consequences

- `pre-rebase` and `singularity-adr` judge the checkout they were started
  in, and a foreign environment cannot redirect them.
- The pre-push verdict still sees the objects of the commits being pushed.
- A fixture that creates a repository inside a hook writes its objects into
  its own repository.
- The owner's list is longer, and every consumer of it — the fixtures, the
  gates, the hooks — reads it from the one place.

## Links

- ADR `2026-10-23-a-test-fixture-must-not-reach-the-developers-repository.md` —
  the damage that made the rule, measured
- ADR `2026-10-25-the-git-environment-is-dropped-once.md` — the first answer
  to the same question, and the helper it introduced
- `scripts/src/sgate/gatekit/gitenv.py` — the canon
