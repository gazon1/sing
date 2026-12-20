---
title: 'The CI gate is the only verdict of a green commit'
date: 2026-12-17
status: accepted
tags: ['release', 'ci', 'tooling', 'security']
issue: '#3648'
---

# The CI gate is the only verdict of a green commit

## Context

The release pipeline had three places that answered the question "is this
commit green?", and the three answers did not have to agree.

The semantic-release workflow asked GitHub itself. It polled the workflow
runs of the exact SHA, took the one with the greatest id as "the current
run", waited for it and interpreted its conclusion. That definition does not
hold: a rerun increases `run_attempt` without necessarily creating a new
`run_id`, so the greatest id is not a reliable name for the latest attempt.
And the whole loop was a second implementation of the aggregation CI already
performs — a copy of a rule, in a place where a copy can drift.

The publisher asked a second, different question. It ran
`gh run list --workflow ci.yml --commit "$GITHUB_SHA" --status success --limit 1`,
and the filter was applied *before* the sample was limited: the server
answered with the first successful run of that commit, so a commit whose
latest run failed passed the check as long as some earlier run of it had
succeeded.

The gate itself was a hand-written shell script inside `ci.yml`. It was
correct, but it was the third copy of a rule — which jobs may be skipped,
which must succeed, and how a failure differs from a cancellation — and the
copy was the one that decided whether a release could happen.

## Idea

One owner for the verdict, one name for it, and no second opinion.

The name already exists: `CI gate` is a required status check on `dev` and
`main`. A check with a stable name is a thing every other workflow can ask
about, and a job that needs it can simply wait for it.

## Decision

**The `ci-gate` job of `ci.yml` is the only verdict of a green commit, and
the release pipeline reaches the verdict through it rather than around it.**

1. `ci-gate` keeps its job id `ci-gate` and its check name `CI gate`, runs
   with `if: always()`, and aggregates its lanes with
   `re-actors/alls-green`, pinned to the commit of the v1.3.0 release
   (`b5b5b37504aa4183270bd3d855c52a67f212be35`). The action is given
   `jobs: ${{ toJSON(needs) }}` and the list of skips the event allows, and
   nothing else: no `allowed-failures`, so a failure is a failure.
2. The policy of the lanes is written down once, in the gate itself, per
   event and per branch. `changes` is never skippable — it decides which
   lanes apply, so a gate that could not read it could not judge the others.
   For a push to `main`, the release-critical post-merge gate, `static`,
   `tests`, `concurrency` and `android` may not be skipped.
3. The release-policy corpus selects the `static` lane on its own. The
   check that guards the release rules lives inside `static`, and the corpus
   that selects it (`package.json`, `package-lock.json`, `.releaserc.json`,
   `mise.toml`, the release workflows, the policy tests) is not part of
   `scripts/**` or `config/**`. A pull request that changes only the release
   toolchain would otherwise skip `static` — and with it the release-policy
   check — silently, because a pull request to `dev` is allowed to skip the
   `static` lane.
4. The publication of the Allure report is advisory. It runs and its failure
   is visible, but it is not a job the gate waits for.
5. `semantic-release.yml` is a **reusable workflow**. Its production runs
   are started by a job of `ci.yml` that `needs: [ci-gate]`, exists only on
   a push to `main`, and calls it with `publish: true`. The reusable workflow
   contains no CI polling: it never asks GitHub whether CI passed.
6. The publisher verifies the same gate independently, through the Checks
   API: the check runs of the exact commit, filtered to the latest attempt,
   must contain exactly one check named `CI gate`, made by GitHub Actions, for
   that SHA, concluded `success`. A missing check, an ambiguous check, an
   unfinished check, a check of another commit and an API that did not answer
   are refusals — the publisher publishes nothing.

The manual path is a dry run and only a dry run: `workflow_dispatch` has no
input that turns it into a publication, and the dry run runs
`semantic-release --dry-run --no-ci` without the App token.

## Rationale

Three answers to one question is three chances to answer it differently, and
the differences are silent: a release cut from a commit the gate had failed,
a publisher that accepted an old success, a copy of the aggregation that
drifted from the original.

Making the caller wait for the gate removes the question rather than
answering it better. Inside a called workflow the `github` context is the
caller's, so `github.sha` is the commit the gate judged — the exact-SHA
contract becomes a property of the call instead of a comparison somebody has
to write. `uses: ./.github/workflows/semantic-release.yml` resolves to the
workflow file of the caller's commit, so the release is computed from the
state CI tested and never from a later tip of `main`.

The publisher keeps its own verification because the publisher is the last
thing between a green commit and a public release, and it must not trust the
chain that produced the tag. It is a second line of defence, not a second
authority: it decides nothing about what the release is called, and it can
only refuse.

The Checks API is the right shape for that verification. The endpoint names
the commit, so the verdict can only be the verdict of that commit;
`filter=latest` answers with the most recent attempt of the check, so a
rerun replaces the verdict instead of adding a second verdict to choose from;
and the app slug and the conclusion have to match, so a check of the same
name from another source cannot vouch for CI.

The aggregation was delegated rather than rewritten. The rule "a job that was
skipped because a dependency failed looks like a success to a gate that only
asks whether the job succeeded" is easy to get wrong, and `re-actors/alls-green`
is the maintained implementation of it. It is pinned to a commit, so the
behaviour of the gate cannot change under the repository.

## Consequences

- The release workflow has no `actions: read` permission and no polling loop
  any more; the manual path cannot publish, because the input that would
  publish it only exists on the caller's side.
- The publisher needs `checks: read` to read the check runs. It has no
  `actions: read` any more: the run list is not consulted.
- The `CI gate` check name stays the required status check on `dev` and
  `main`. A branch protection rule that named the old check keeps working,
  because the name did not change.
- The gate is still a `needs`-based job, so a failing lane makes the gate
  run and fail rather than silently disappear — and the release job, which
  needs the gate, does not start.
- `scripts/tests/test_allure_publication_workflow.py` runs the policy step
  of the gate with the event it reads. The module that ran the publisher's
  verdict step against a controlled `gh` answer — an old success does not pass
  for a newer failure, a missing, unfinished, cancelled or failed check does
  not pass either — was removed in PR #3674, so that half of the verdict is no
  longer checked automatically.

## Links

- Issue #3648; parent #3576; the release decisions of #3636, #3637 and #3578
- `.github/workflows/ci.yml`, `.github/workflows/semantic-release.yml`,
  `.github/workflows/release.yml`
- `docs/how-to/release.md`
- `docs/decisions/2026-12-16-semantic-release-owns-the-version-tag-and-notes.md`
- `docs/decisions/2026-12-16-the-release-pipeline-is-scoped-by-environments.md`
