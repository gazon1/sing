---
title: 'The publisher re-checks that the release is still current'
date: 2026-12-19
status: accepted
tags: ['release', 'ci', 'semver', 'tooling']
issue: '#3674'
---

# The publisher re-checks that the release is still current

## Context

The publisher proved, in its `meta` job, that the tag it publishes is the
release `main` points at: the tagged commit has to be in `main`'s history, and
no other release tag may point at a commit that comes after it. That proof was
made in the first minutes of the run.

Everything after it was slow. The Android build, the Linux build, the staging
tree, the smoke over HTTPS, the upload of the draft, the production publish -
minutes, sometimes tens of them. In that time `main` moves on, and
semantic-release may tag it: a newer release appears, and the release that is
being built is no longer the release of `main`.

The old publisher did not notice. Its last check before
`gh release edit --draft=false` asked only whether the tag still pointed at the
commit CI had verified - a question about the *tag*, not about the *release*.
A superseded release therefore passed every gate and was published, with its
artifacts and with the production DNF repository serving its RPM: a release the
project had already moved past, published as if it were the newest one.

The workflow-level `concurrency: release-${{ github.ref }}` does not help. It
serializes the runs of the *same* ref, and two releases are two refs.

## Idea

Ask the question again at the points where the answer can still change the
outcome, and let the existing rollback answer for the state that a refusal
leaves behind.

## Decision

1. **The publisher asks twice, with the one script that owns the question.**
   `scripts/release/release-versions.sh --check-latest-release` is called at two
   control points: right before the tested repository is promoted to
   production, and right before the draft is published. No second algorithm
   compares tags.
2. **The state is fetched, not remembered.** Each check fetches `main` and the
   tags from the remote first, and the publisher checks out the whole history
   (`fetch-depth: 0`) instead of one commit. A history that cannot establish
   the order of two tags cannot prove that a release is current, and a fetch
   that fails is a refusal and not a pass.
3. **A refusal before the promotion changes nothing.** The production
   repository is not touched, the draft stays a draft, and the job fails.
4. **A refusal after the promotion rolls the production repository back.** The
   existing rollback (`Roll back the production repository` -> `Publish the
   production rollback` -> `Verify the production rollback`) now also answers to
   the failed last check, so the tree that was live before this run is put back
   and confirmed over HTTPS. A release that is not published must not leave the
   production repository serving the files of a release that was never
   published.
5. **The refusal is reported as a failure.** The report step refuses to report
   success when the last check failed and the rollback was not confirmed, so
   the publishing step - which has no `always()` of its own - never runs.
6. **The window is minimized, not claimed to be closed.** The check and the
   publication are two operations of GitHub and not one atomic operation. The
   two control points shrink the window to the seconds between them; the
   residual race is stated rather than denied, and it is caught by the next
   release rather than by a lock.

## Rationale

The alternative - one check at the beginning - is what the pipeline had, and
the audit showed exactly what it costs: a release can be published after it has
been superseded, and nothing in the pipeline notices. The other alternative, a
global lock around the whole publication, would serialize the releases of the
project against each other and would still not make the check and the
publication one operation; it buys a queue, not an answer.

Two checkpoints are the smallest change that closes the window the audit
found. The first one is the cheap one: it runs before the promotion, where a
refusal costs nothing but a failed job. The second one is the expensive one -
it runs when the artifacts are built, the draft carries its files and the
production repository has been rewritten - and it is the one that needs the
rollback, because at that point a refusal has already changed something.

The rollback was already there, and it already knew how to restore a tree and
how to prove over HTTPS that it was live. Widening its condition is a smaller
change than building a second recovery path, and it keeps one rule for every
reason a publication can be abandoned: a failed smoke and a superseded release
are the same situation - the production tree does not match a published
release - and they are now repaired by the same steps.

The check reads the repository instead of the checkout on purpose. The
publisher checks out the tagged commit, and the history of that commit says
nothing about the tags that appeared after it: a check that read the checkout
would answer "yes" for exactly the releases it is meant to refuse. The fetch
is also what makes an unreadable remote a refusal instead of a silent pass.

## Consequences

- `.github/workflows/release.yml` has two new steps in the `publish` job and a
  wider rollback condition. The publisher checks out the whole history.
- The module `scripts/tests/test_release_update_channels.py` used to run the
  shell of both checkpoints against a real git repository - a real `origin`,
  real tags, and a checkout that was taken before the newer release existed -
  and proved that a superseded release is refused, that a state that cannot be read is not a
  pass, and that an incomplete history cannot prove currency.
- The requirement register of the release system (`specs/017-release-pipeline`)
  carries **FR-043**: a superseded release is not published, the check is made
  again at the control points, and a refusal after the promotion restores the
  previous production repository.
- The limitation is written down: the check and the publication are not one
  atomic operation. A release that becomes superseded in the seconds between
  the last check and `gh release edit` can still be published; the next release
  is the one that corrects the history, and the production repository of the
  newer release overwrites the older one.

## Links

- Issue #3674
- `scripts/release/release-versions.sh` - `--check-latest-release`
- `.github/workflows/release.yml`
- `specs/017-release-pipeline/spec.md` - FR-043
- `docs/how-to/release.md`
