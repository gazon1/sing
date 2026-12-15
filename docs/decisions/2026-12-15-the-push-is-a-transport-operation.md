---
title: "The push is a transport operation, and CI owns the merge result"
date: 2026-12-15
status: accepted
tags: [ci, process, testing, hooks]
issue: '#3643'
supersedes: [2026-10-20-pre-push-detekt-reruns-only-detekt, 2026-10-23-a-push-keeps-its-exit-code-and-its-connection, 2026-10-23-the-local-verdict-judges-what-the-change-reaches, 2026-10-23-the-verdict-names-the-commit, 2026-10-23-the-verdict-reads-the-tree-it-does-not-correct-it, 2026-10-25-the-hook-does-not-name-a-gate, 2026-10-28-the-detekt-verdict-is-about-the-pushed-tree, 2026-11-07-the-formatting-gate-judges-the-sources-the-push-touches, 2026-11-08-the-gate-suite-judges-the-modules-the-push-touches, 2026-11-09-the-pre-push-hook-judges-the-push-not-the-repository, 2026-11-09-the-push-scope-is-what-the-tree-carries]
---

# The push is a transport operation, and CI owns the merge result

## Context

For a long time the repository had two enforcement mechanisms. GitHub had
gates, but they were advisory in fact: branch protection could not be set on
the plan the repository was on (ADR
`docs/decisions/2026-10-07-branch-protection-is-unavailable.md`), so a merge
was made by a person who had run something by hand, or by nothing at all.

The second mechanism was the pre-push hook. `.githooks/pre-push` delegated to
`scripts/pre-push-hook.py`, and for each pushed ref that script could create
detached worktrees for the pushed commit and for the base, run structural
gates, rerun the failing ones against the base to tell introduced findings
from existing debt, run affected tests, run easement, invoke Gradle and
Detekt through `scripts/pre-push-verdict.py`, and query GitHub with `gh` for
an advisory CI status.

That was a five-minute pipeline on every push, and it was paid for again on
every force-push (issue #1463). It was also careful: it identified the pushed
SHA, handled several refs at once, computed touched files merge-aware, compared
against a base, scrubbed the Git environment, and cleaned up after itself.
Those protections were real, and they are the reason the removal below is a
decision and not an accident.

The repository is public now, the branch rule is set, and the required
contexts run on every pull request (ADR
`docs/decisions/2026-12-15-the-merge-gate-is-a-required-ci-check.md`).

## Idea

The hook judged a tree that was not the tree GitHub merges: the merge result
is a different commit, with the base folded in. A check that runs on the
pushed tree can be green while the merge result is broken, and no amount of
care in the hook fixes that — the tree it would have to judge does not exist
locally. The only place that tree exists is CI, and CI can be required.

So: make the push transport, and let the required checks own the merge.

## Decision

- The pre-push hook is removed: `.githooks/pre-push`, `scripts/pre-push-hook.py`,
  `scripts/pre-push-verdict.py`, `scripts/pre-push-ratchet.py`,
  `scripts/src/sgate/gatekit/pre_push.py`, `config/hooks/pre-push.json`, and
  their tests go away. Nothing is installed and nothing is registered.
- The verdict-cost machinery goes with them: the measured cost of a push-time
  verdict is not a thing that exists any more, so `docs/testing/gate-costs.md`
  loses its verdict block and `scripts/src/sgate/gate_costs.py` loses the code
  that rendered it.
- Every check the hook used to run has an owner now. The table in
  `docs/architecture/registering-a-gate.md` says which CI job runs it and
  which required context covers it.
- `main` requires `CI gate` and `easement`, with `strict` on, so both run
  against the merge result and the merge is blocked while either is red.
- No local command replaces the hook. `./check.sh` and `hk check --all`
  remain, they are run by hand, and they are not wired into Git.

## Rationale

A local hook is not a security boundary. It can be bypassed with
`--no-verify`, it does not run for pushes made from a CI job or from another
tool, and it judges a tree the merge does not contain. A branch rule is the
boundary: it cannot be bypassed by a developer's shell, and it judges the
commit GitHub is about to publish.

Keeping the hook until the rule was set was the right order, and the rule is
set now. Keeping it afterwards would mean paying for a second, weaker,
partial copy of the same checks on every push — the multi-minute cost the
issue is about — while the authoritative copy ran anyway.

The two things the hook was careful about have a home now. The merge result
is checked, because `strict` makes GitHub build it and run the checks on it.
The pushed SHA was never the interesting tree anyway; the merge result is.

## Consequences

- `git push` no longer creates worktrees, runs Python gate suites, invokes
  easement, starts Gradle, or calls `gh`. It pushes.
- A developer who wants the checks before pushing runs `./check.sh` or
  `hk check --all` by hand. The cost is visible, and it is not paid by every
  push.
- The merge is blocked by a red check instead of by a local habit. The proof
  is a pull request with a deliberately failing change: on 2026-12-15 pull
  request #3657 carried a file that breaks a required check, `CI gate` went red
  while `easement` stayed green, the pull request's merge state was `BLOCKED`,
  and GitHub refused the merge — *2 of 2 required status checks have not
  succeeded* (HTTP 405). The pull request was closed and its branch deleted
  after the verdict was read.
- `scripts/ci-verdict.py` stays: it queries what GitHub thinks of a commit and
  is a report, not a check.
- The eleven decisions that described the hook's behaviour are superseded.
  They are kept as the record of what it was careful about; the reasoning
  still describes a correct way to judge a tree, it just is not the way this
  repository judges a merge any more.

## Links

- `docs/architecture/registering-a-gate.md` — the ownership table
- `docs/decisions/2026-12-15-the-merge-gate-is-a-required-ci-check.md` — the rule
- `docs/decisions/2026-12-15-the-hooks-are-installed-per-worktree.md` — the hooks that remain
- Issue #3643 (parent #3641), #1463
