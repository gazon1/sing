---
title: 'The merge gate is a required CI check, and the table says who owns what'
date: 2026-12-15
status: accepted
tags: ['ci', 'process', 'testing', 'hooks']
issue: '#3643'
supersedes: [2026-10-07-branch-protection-is-unavailable]
---

# The merge gate is a required CI check, and the table says who owns what

## Context

The repository has had a required check on paper for a long time. The
`ci-gate` job was named so that it could be the one context a protected branch
requires, and the header of `ci.yml` carried the command that would set it.

The rule could not be set. Branch protection is a feature of the plan the
repository was on, and the decision of 2026-10-07 recorded the consequence
honestly: the gates were advisory in fact, the only enforcement that ran was
the local pre-push hook, and every merge was made without a gate.

The repository is public now, and the API answers:

```
$ gh api repos/gazon1/sing/branches/main/protection
{"message": "Branch not protected", "status": "404"}
```

Nothing was wrong with the rule. It was never set.

## Idea

1. Set the rule: `main` requires the aggregate gate.
2. Say what each check belongs to, so that no check has no owner and no
   owner has no check.
3. Name the second context, so that a required check says what it is.

## Decision

- `main` is protected. The required status checks are `CI gate` and
  `easement`, with `strict` on (the branch has to be up to date, so the
  checks run against the merge result) and `enforce_admins` on.
- The easement job is named `easement`. Without a name, its status context
  would be the job id — `check` — which says nothing about what has to be
  green.
- The ownership table is the "Who owns which check" section of
  `docs/architecture/registering-a-gate.md`: every check this repository
  runs, the CI job that owns it, the context that has to be green, and the
  checks that are advisory on purpose.

## Rationale

A gate that nobody enforces is a convention. The difference between "the
checks are green" and "the checks are green, and the merge is blocked
otherwise" is the whole difference between a report and a gate, and it costs
one API call.

The aggregate context is the right one: a branch protection rule that listed
every leaf would have to be edited every time a lane was added, and the lane
that was forgotten would be the lane nobody noticed was missing. The
`ci-gate` job already asserts that every leaf it needs finished and none of
them failed.

The second context is the architecture boundary check. It lives in its own
workflow, so it cannot be a leaf of the aggregate — and a check that is not
required is a check that is advisory, whatever the page says.

## Consequences

- A pull request into `main` cannot merge while `CI gate` or `easement` is
  red, pending or missing. That includes merges by an administrator.
- The checks judge the merge result, not the tip of the branch.
- The local pre-push hook is no longer the only enforcement there is — which
  is what makes retiring it honest (#3643).
- A required context that never reports blocks every merge. The two contexts
  above are reported on every pull request: `CI gate` by the aggregate job
  and `easement` by the easement workflow, both of which run on
  `pull_request`.
- The table has to be kept in step with the workflows. A check that is added
  without an owner is a check nobody waits for.

## Links

- `docs/architecture/registering-a-gate.md` — the table
- `.github/workflows/ci.yml`, `.github/workflows/easement.yml`
- Issue #3643 (parent #3641)
