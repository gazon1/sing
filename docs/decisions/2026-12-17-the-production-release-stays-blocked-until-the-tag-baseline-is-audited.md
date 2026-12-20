---
title: 'The production release stays blocked until the tag baseline is audited'
date: 2026-12-17
status: accepted
tags: ['release', 'ci', 'semver', 'security']
issue: '#3640'
---

# The production release stays blocked until the tag baseline is audited

## Context

The release pipeline was migrated to one architecture: semantic-release owns
the version, the tag and the notes; CI owns the verdict; `release.yml` owns the
build, the signatures and the publication. The migration is done. What the
migration did not do is make the pipeline safe to switch on for production, and
three things were quietly standing between the pipeline and production.

**The bootstrap was assumed.** The `v*` tags of this repository were created by
hand, one per release attempt. The first automatic release counts from the
highest stable tag of the branch, so which tag that is decides the version of
the first release. The test suite proved the rule — a candidate is not a stable
release — on a fixture with a made-up `v0.1.0` tag, which proves the rule and
proves nothing about this repository. `config/docs/releases-snapshot.json`
lists the three releases that carry assets; the history carries twelve tags.
A snapshot is a note about the history, not the history.

**The tag ruleset does not exist.** The publisher listens for `v*` tags
(`on: push: tags: ["v[0-9]+.[0-9]+.[0-9]+*]"`), so a tag pushed by a person
starts the whole publisher and ends in a public release of a version that no
commit earned. The rule that only the release automation may create a `v*` tag
was written down and never created: on 2026-12-17
`gh api repos/gazon1/sing/rulesets` answers `[]`, the repository variable
`RELEASE_APP_ID` and the secret `RELEASE_APP_PRIVATE_KEY` are absent, and
`gh api repos/gazon1/sing/installation` answers `401` — the release App does
not exist either.

**The freshness check is not atomic.** The release is cut from a commit that
has to be `main`'s tip, and the workflow checks that twice. The tag is pushed
in between, by a third step, with `git push --tags` — an unconditional update
of a ref. Two sequential checks and a push are not one act: `main` can advance
in the seconds between the last check and the push. There is no GitHub
primitive that closes this: the REST API can create a tag from a branch name,
but that tags `main`'s *current* tip, which is a different commit and a worse
race; `git push --force-with-lease` leases the ref that is written (the tag),
not the branch that is read.

And there was no rehearsal to fall back on. The documentation proposed cutting
the first production release on a prerelease tag. But `.releaserc.json`
publishes from `main` only, and the manual run of `semantic-release.yml` is a
dry run that pushes no tag — so nothing in the pipeline can produce a
prerelease tag at all.

## Idea

Write down what is true, measure what can be measured, and let the rest be a
named blocker owned by a person.

## Decision

**The production automation stays off until the baseline is audited and the
repository-side preconditions exist. What is measured is written down with its
measurement; what is not measured is a blocker, not a claim.**

1. **The bootstrap is measured, not assumed.** The twelve tags of the history
   are `v0.1.0`, `v0.2.0`, `v0.2.1`, `v0.2.1-rc.1`, `v0.2.2` and
   `v0.2.3-rc.1` … `v0.2.3-rc.7`; all of them are inside `main`'s history, and
   nothing in the pipeline deletes, moves or rewrites them. The base of the
   first automatic release is the highest **stable** tag, `v0.2.2` — the
   candidate series does not move the version forward, and the stable `0.2.3`
   was never published. A dry run of the real `semantic-release` over a clone of
   `main` at `107a5a056dca4c54dd9258c0583c626ce41a563f` (2026-12-17) reported
   `Found git tag v0.2.2 associated with version 0.2.2 on branch main`, `Found
   1296 commits since last release` and `The next release version is 0.3.0`.
   That is a measurement of that day, not a fixed version: the version is
   computed from the commits that are on `main` when the release happens. The
   baseline is read from git; `config/docs/releases-snapshot.json` is never a
   substitute for it.
2. **The tags are not touched.** Nothing in the pipeline moves, rewrites or
   deletes a `v*` tag. The tags are the input of the version calculation and
   nothing else.
3. **The tag ruleset is a precondition, not a follow-up.** The ruleset that
   refuses a `v*` tag whose actor is not the release automation has to exist
   before the production automation is switched on. It is created outside the
   repository, by the operator, against the real identity of the release App.
   No App id, slug or installation id is written down anywhere in this
   repository: the App does not exist yet, and a ruleset that names an actor
   that does not exist refuses every tag — the pipeline's own included — and
   fails in a way that looks like a broken release rather than like a missing
   precondition.
4. **The freshness window is a stated limitation.** Both checks stay: the
   commit has to be contained in `main`, and it has to be `main`'s tip. The
   App token is minted before them, so that the last check is the last thing
   before the release starts and minting is not part of the window. The window
   itself is not closed and is not described as closed: it is a few seconds
   wide, closing it is a change of the repository merge policy (`main` must not
   advance while a release is in flight), and that change is the operator's
   decision. What survives the window is that the tag points at the commit CI
   verified, and that the publisher refuses a tag whose commit has no green
   `CI gate` of its own.
5. **No rehearsal mechanism is invented.** The pipeline as it stands cannot
   produce a prerelease tag, so the choice of a safe rehearsal mechanism is an
   operator decision, taken outside this repository. The constraint is written
   down: a rehearsal may not allocate or publish a version on `main`, and it
   may not become a second release authority.
6. **Issue #3640 stays open.** The selection of the base is measured; the
   inventory — the frozen list of which tags were really published, with which
   artifacts and which version codes — and the recovery and rollback drill of a
   partially failed release are not done.

## Rationale

A pipeline that claims to be ready when its preconditions are missing is worse
than a pipeline that says what is missing: the first claim is believed, and the
first production release of a version nobody allocated is published before
anyone notices.

The bootstrap was worth measuring rather than reasoning about, because the rule
is simple and the data is not: the rule says *the highest stable tag*, and the
history says *twelve tags, of which one is stable and highest*. A fixture with
a made-up `v0.1.0` proves the rule; only the history proves the answer. The
measurement is a dry run of the real tool over a clone of the real branch, so
it is the answer the pipeline gets, not an answer about the pipeline.

The ruleset is a precondition because of what it protects. The publisher is
triggered by a tag, and a tag is a version. A ruleset that refuses every actor
but the release automation turns the trigger into a closed door for everyone
else — including a tired maintainer at an inconvenient hour, which is exactly
the moment a hand-pushed tag is most likely.

The freshness limitation is stated rather than papered over. Two checks and a
push are three steps, and no amount of ordering turns them into one act. A test
that asserts the order of the steps would prove that the workflow reads well
and would prove nothing about the race; the honest thing is to name the race,
name its size, and name what would close it — a merge policy that this
repository does not own.

Not inventing a rehearsal is the same discipline. A rehearsal mechanism built
now, to satisfy a sentence in a document, would be a second release authority
wearing the pipeline's clothes — and the operator's credentials would be the
ones that run it.

## Consequences

- The baseline is proved by tests that read the real history:
  `scripts/tests/test_release_policy.py` refuses a checkout whose published
  tags have gone missing, points a tag out of `main`'s history, reads the
  snapshot only to prove that it cannot stand in for the history, and runs the
  real semantic-release over a clone of `main` to check that the base is the
  highest stable tag and that the next version is above every published
  version. When a checkout carries no history, the test says so and skips — a
  skip is never reported as a pass.
- The workflow says what its checks do and do not promise, in the place where
  the checks are: the comment above them in
  `.github/workflows/semantic-release.yml`, and `docs/how-to/release.md`.
- The operator prerequisites are written down as prerequisites, with the state
  of the repository as it was read on 2026-12-17: the tag ruleset, the release
  App (`RELEASE_APP_ID`, `RELEASE_APP_PRIVATE_KEY`), the environments
  (`android-signing`, `windows-signing`, `production`) and the fingerprint
  variable `ANDROID_CERT_FINGERPRINT`.
- The pull request that carries this decision does not make the pipeline
  production-ready, and does not say that it is. #3640 stays open, and the
  operator prerequisites stay operator prerequisites.

## Links

- Issue #3640; #3636, #3648
- `docs/how-to/release.md` — the bootstrap, the tag ruleset, the freshness
  limitation, what is still open
- `docs/how-to/update-channels.md` — the recovery and rollback drill that is
  still to be run
- `.github/workflows/semantic-release.yml` — the two checks and what they
  promise
- `scripts/tests/test_release_policy.py` — the baseline tests
- `docs/decisions/2026-12-16-semantic-release-owns-the-version-tag-and-notes.md`
- `docs/decisions/2026-12-17-the-ci-gate-is-the-only-verdict.md`
