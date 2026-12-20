---
title: 'The release automation has a named off switch'
date: 2026-12-18
status: accepted
tags: ['release', 'ci', 'security']
issue: '#3674'
---

# The release automation has a named off switch

## Context

The production release is switched on by the operator, on a repository that
still has no tag ruleset, no release App and no rehearsed recovery. A system
that can be started must be able to be stopped — and the stop must be cheap,
must not destroy what was published, and must not open a hole that the
automation was closing.

The obvious wrong answers are both destructive. Deleting the workflow file
removes the record of how a release was made and leaves the tag ruleset
without the workflow that it was written for. Deleting the published releases
and the `gh-pages` repository takes back versions that users already have.

There is a subtler wrong answer: switching the automation off *and* removing
the tag ruleset, on the theory that the ruleset only matters while the
automation runs. The ruleset is what refuses a hand-made `v*` tag — and a
person allocating a version by hand is exactly what happens when nobody is
watching the pipeline any more.

## Decision

**The off switch is the caller, and nothing else is touched.**

1. The `release` job of `ci.yml` is the only caller of `semantic-release.yml`.
   Removing that job — or making its condition false — stops the allocation
   of versions, the creation of tags and the creation of drafts. No push to
   `main` reaches the version authority any more.
2. **The tag ruleset stays.** It refuses a `v*` tag whose actor is not the
   release automation, and that is the point of it whether or not the
   automation runs.
3. **The secrets of the environments may be emptied** — the jobs that read them
   do not run while the caller is gone — but nothing else about the
   environments changes.
4. **The published releases and the package repository stay.** Switching the
   automation off does not take a release back; `gh-pages` keeps serving the
   last published repository.

And the same discipline on the way up: **the automation is switched on by the
operator, and the operator is the one who decides when.**

## Rationale

The caller is the smallest thing that can stop the system, and it is the only
place where the decision is visible. Every other part of the pipeline — the
publisher, the signing environments, the ruleset — is either an effect of the
caller or a guard that outlives it. A stop that has to dismantle the guards
is a stop that leaves the system weaker than it found it.

Keeping the ruleset is the part that looks like an oversight and is not. The
automation and the ruleset protect different things: the automation allocates
versions, the ruleset refuses the versions that nobody allocated. Turning the
first one off does not make the second one unnecessary — it makes it the only
thing left.

## Consequences

- The off switch is written down in `docs/how-to/release.md` as a procedure
  with its steps and its limits, so it can be executed by a person under
  pressure without reading a workflow file.
- Nothing in the repository has to be deleted to switch the automation off,
  and nothing that was published has to be undone.
- The switch is not self-applying: it is a change to `ci.yml` that a person
  writes and merges, like every other change to this repository.

## Links

- Issue #3674; #3640
- `docs/how-to/release.md` — "Turning the automation off"
- `.github/workflows/ci.yml` — the caller
- `.github/workflows/semantic-release.yml` — the version authority
- `docs/decisions/2026-12-17-the-production-release-stays-blocked-until-the-tag-baseline-is-audited.md`
