---
title: 'The pull request title check is part of the merge gate'
date: 2026-12-18
status: accepted
tags: ['release', 'ci', 'tooling']
issue: '#3639'
---

# The pull request title check is part of the merge gate

## Context

The release pipeline reads the commit subject of a squash merge, and a squash
merge takes that subject from the pull request title. The title is therefore
part of the release contract: a title that is not a Conventional Commit is a
commit that never bumps a version, and the failure is silent — it shows up in
the release notes, or does not.

The check that lints the title was a workflow of its own,
`.github/workflows/pr-title.yml`, with a job named `Conventional Commit title`.
It was a correct check: read-only permissions, no secret, the title read out
of the event payload, commitlint installed from the repository's own lockfile,
so it ran for pull requests from forks as well.

It was also a check that blocked nothing. The branch protection of `dev` and
`main` requires exactly two contexts — `CI gate` and `easement` — and a
workflow of its own is a check run of its own: nothing in the merge reads it.
The documentation, meanwhile, described a third required context and a `gh api`
call that would put it on the branch. That call had never been made. The rule
was written down in three documents and existed in none of them.

The gap was invisible in the common case: a malformed title was reported by a
red check next to a green merge, and everybody read the green one.

## Idea

The thing that judges the merge has to judge the title.

The gate is the one verdict the merge reads — the ADR
`docs/decisions/2026-12-17-the-ci-gate-is-the-only-verdict.md` gave it that
name and that job. A check that is not a job the gate waits for is a report,
not a gate, whatever its result is.

## Decision

**The title check is a job of `ci.yml`, and the merge gate waits for it. The
branch protection does not change.**

1. The `pr-title` job of `ci.yml` lints the title with commitlint, exactly as
   the separate workflow did: the title comes out of the event payload, the
   linter is installed from `package-lock.json` without lifecycle scripts, the
   checkout keeps no credentials, the job asks for `contents: read` and reads
   no secret. It runs for pull requests from forks.
2. The job is in the `needs` of `ci-gate`. The aggregation is handed every job
   the gate waits for and names no `allowed-failures`, so a title that is not a
   Conventional Commit fails the gate.
3. The policy of the gate never lists `pr-title` among the jobs a pull request
   may leave out: the job runs for every pull request, and a skipped title
   check is a failed title check. On a push, on the schedule and on a manual
   dispatch there is no pull request and no title; the job is skipped there,
   and the policy allows exactly that skip — otherwise the gate would be red
   on every push.
4. The separate workflow is deleted. One owner for the check: a second
   workflow that lints the title is a second verdict, and the two can disagree
   about which title is the current one.
5. `ci.yml` listens to `edited` as well as to `opened`, `synchronize` and
   `reopened`. A title can be fixed — or broken — without a push, and the
   branch protection reads the check run of a commit: a verdict that is not
   re-judged after the edit is a verdict about a title that no longer exists.
6. The grammar does not change. The check reads the Conventional Commits rules
   from `package.json` and the versions from `package-lock.json`; there is no
   second source of rules and no second linter.
7. The required status checks stay `CI gate` and `easement`. The merge
   verdict is one context, and the title is inside it.

## Rationale

The alternative was to put `Conventional Commit title` into the branch
protection as a third required context. It was rejected for three reasons.

It needs an administrative change outside the repository: the rule would live
in the settings of the GitHub installation, and nothing in the tree would say
that it is missing. The failure mode of that arrangement is exactly the one
this repository just had — a rule described in the documentation and never
applied to the branch. A property that only holds if somebody remembers is not
a property.

It splits the verdict. The merge would read two check runs, one of them from a
workflow that CI knows nothing about, and the question "is this pull request
mergeable" would have two answers again — the same mistake the CI-gate ADR
removed from the release pipeline.

And it is unnecessary: the check is a lint of a string that the event payload
already carries. It reads no secret, asks for no write permission and needs no
history — so it can live inside the pipeline that runs for forks anyway. The
only thing the separate workflow bought was a fast red check next to a green
merge, which is the thing that was wrong.

The `edited` event is the price of a verdict that cannot go stale. It also
fires on a body edit and on a base change, so the pipeline runs more often
than it did. That is the smaller cost: a redundant run of the fast lane
against a merge that a stale green verdict would have allowed.

## Consequences

- A pull request whose title is not a Conventional Commit is blocked by the
  merge, with no change to the branch protection and no operator step.
- The check run `Conventional Commit title` is now a job of the `CI` workflow
  instead of a workflow of its own. The name is the same; the parent is not.
- The pipeline runs again when a pull request's title or body is edited.
- `docs/architecture/registering-a-gate.md`, `docs/how-to/release.md` and
  `docs/architecture/ci.md` describe the title check as part of the gate, and
  the `gh api` call that would have added a third required context is gone:
  the rule it wrote down was never true.
- `scripts/tests/test_pr_title_check.py` proves the merge-blocking property
  and not only the lint: the job is one of the jobs the gate waits for, the
  policy never forgives its skip on a pull request, the aggregation forbids no
  failure, and the job may not fail without a verdict (`continue-on-error`).
  The same module runs the real linter over the examples the convention names.
- The release-policy corpus names the new test module, so a change to it
  still selects the lane that runs the release-policy check.

## Links

- Issue #3639; parent #3584; epic #3576
- `.github/workflows/ci.yml`
- `scripts/tests/test_pr_title_check.py`
- `docs/architecture/registering-a-gate.md`, `docs/how-to/release.md`,
  `docs/architecture/ci.md`
- `docs/decisions/2026-12-17-the-ci-gate-is-the-only-verdict.md`
- `docs/decisions/2026-12-16-semantic-release-owns-the-version-tag-and-notes.md`
