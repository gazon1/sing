---
title: 'The promotion of dev into main is a merge commit'
date: 2026-12-24
status: accepted
tags: ['release', 'ci', 'tooling']
issue: '#3878'
---

# The promotion of dev into main is a merge commit

## Context

The repository has two long-lived branches: `dev` is the integration
branch and the default branch, `main` is the production/release branch.
The move between them is a reviewed pull request with head `dev` and base
`main`, and the release of the whole application hangs on it.

The repository's own merge policy for ordinary feature pull requests is a
**squash**: the pull request title becomes the commit subject, and the title is
linted by commitlint in the `Conventional Commit title` job of CI, inside
the gate that blocks the merge (ADR
`docs/decisions/2026-12-18-the-pr-title-check-is-part-of-the-merge-gate.md`).

That policy does not survive the promotion. A squash merge puts ONE new commit
on `main` and leaves the commits of `dev` outside it; a rebase merge rewrites
them. In both cases the history of `dev` is not in the history of `main`,
and the consequences are not cosmetic:

- the next promotion presents the work that was promoted before as if it were
  new, so the diff of the promotion is hard to read;
- the release notes of the next release mention the promoted work again, and
  the version is computed from a subject that is a copy of an old one;
- making the promotion "work" then tempts a reset, a force push or the
  recreation of `dev` — and `dev` is the branch the whole team works on.

The repository allows all three merge methods
(`allow_merge_commit`, `allow_squash_merge`, `allow_rebase_merge` are
all `true`, read 2026-12-24), so the method of the promotion is a choice,
not a constraint — and a choice nobody has written down is a choice that is
made by whichever button somebody clicks.

The release policy reads the commits. semantic-release is configured for
`main` only, it counts the commits that are new since the last tag, and it
computes the version and the notes from their subjects (ADR
`docs/decisions/2026-12-16-semantic-release-owns-the-version-tag-and-notes.md`).
So the subject of the promotion merge commit is an INPUT of the release policy,
and it has to be decided rather than inherited from a button.

## Idea

The promotion is a merge commit, and its subject is a chore.

## Decision

**The promotion pull request (`dev` → `main`) is merged with a merge
commit. Ordinary feature pull requests keep the squash policy. The subject of
the promotion merge commit is fixed, and it is a chore.**

1. The merge method of the promotion is a **merge commit**:
   `gh pr merge <number> --merge --subject ... --body ...`. Never
   `--squash`, never `--rebase`, never `--delete-branch`.
2. The subject is `chore: merge dev into main` and the body says what
   the merge is and that the `dev` tip is a parent of it. Both are written
   down in ONE place — `scripts/release/promote.py` — and the recipes call
   that script.
3. The subject is a **chore**: the pinned
   `@semantic-release/commit-analyzer` reads it as "this commit releases
   nothing" and the release notes generator leaves it out. A promotion therefore
   adds no entry to the notes of the release it produced, and the notes of the
   next release mention the promoted work exactly once.
4. The title of the promotion pull request is
   `chore(release): promote dev to main` — a Conventional Commit, so the
   existing `Conventional Commit title` check is satisfied by the pull
   request the recipe opens. It is **not** a release input: the release reads
   the commits of `dev` and the merge subject above. There is no second
   Conventional Commit parser and no second linter.
5. `dev` is never reset, rebased, force-pushed, recreated or deleted by a
   promotion. The repository does not delete merged branches
   (`delete_branch_on_merge` is `false`), and the recipe never asks
   for it.
6. The operator path is the root justfile:
   `just release-promote` (preflight, then create or show the pull
   request), `just release-promote-merge <number>` (verify and merge, with
   a confirmation), `just release-watch <run-id>` and
   `just release-status` (observe), plus the two non-publishing dry
   runs. There is no recipe that publishes, tags or creates a release by hand.
7. The recipe reads the required status contexts from the **branch protection
   of `main`** rather than from a list in the script, so a context the
   branch demands and the script does not know about is still waited for
   (#3879).
8. The repository-level merge methods are **not** changed. The merge method of
   the promotion is a property of the promotion, and a repository-wide switch
   would change the merge of every pull request — including the ones the
   promotion contract says nothing about.

## Rationale

The alternatives were:

- **Keep squashing the promotion.** Rejected: the commits of `dev` never
  enter the history of `main`, so every promotion re-presents the work
  of the previous one. The fixture in
  `scripts/tests/test_release_promote.py` shows exactly that: after a
  squash, the next promotion carries `feat(notes): add the thing` again.
- **Rebase the promotion.** Rejected for the same reason, and it adds the
  rewriting of commit identities on `main` on top.
- **Make the merge subject the title of the pull request.** Rejected: the title
  is written by a human, and a release input that a human can change without
  review is a release input that can be wrong. The fixed subject is the same
  for every promotion, and it is neutral — a promotion is not a feature.
- **Disable squash and rebase in the repository settings.** Rejected: the
  settings apply to every pull request, and the issue that asked for this
  (#3878) explicitly says not to change the repository-wide behaviour to
  constrain one path. The path constrains itself: the recipe passes
  `--merge` explicitly, and the contract is written down.
- **Enforce the merge method with a ruleset.** Not available for the merge
  method: GitHub's rulesets can require a merge queue or a pull request, not
  "a merge commit". The enforcement here is the recipe and the runbook.

The fixed subject was not guessed. It was run against the pinned
semantic-release in a fixture repository with realistic feature commits and
merge commits: the analyzer reads `chore: merge dev into main` as
"should not trigger a release", the notes of the release mention the promoted
feature once and do not mention the promotion, and the second promotion
releases only the work that was added to `dev` after the first one.
Those facts are the `PromotionPolicyTest` class of
`scripts/tests/test_release_policy.py`; the ancestry of two consecutive
promotions is proved against real git in
`scripts/tests/test_release_promote.py`.

## Consequences

- `scripts/release/promote.py` is the operator's path and the one place
  the merge subject and body are written down.
- The root justfile carries six recipes: `release-promote`,
  `release-promote-merge`, `release-dry-run`,
  `release-build-dry-run`, `release-status`, `release-watch`.
- `docs/how-to/release.md` describes the contract, the operator sequence,
  the UI equivalent and how to verify a promotion;
  `docs/architecture/ci.md` records the merge-method distinction and the
  state of the branch protection that was read on 2026-12-24.
- The pull request title check keeps its place in the gate. The promotion is
  not exempt from it: its title is a Conventional Commit, and the subject that
  the release reads is the fixed one.
- The repository settings are unchanged: all three merge methods stay
  available, `dev` stays the default branch, and no branch is deleted
  after a merge.

## Links

- Issue #3878 (the promotion contract); #3879 (the branch rules that back it)
- `scripts/release/promote.py`, `justfile`
- `scripts/tests/test_release_promote.py`,
  `scripts/tests/test_release_policy.py`
- `docs/how-to/release.md`, `docs/architecture/ci.md`
- `docs/decisions/2026-12-16-semantic-release-owns-the-version-tag-and-notes.md`
- `docs/decisions/2026-12-18-the-pr-title-check-is-part-of-the-merge-gate.md`
