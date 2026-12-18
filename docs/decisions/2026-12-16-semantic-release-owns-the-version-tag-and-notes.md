---
title: 'semantic-release owns the version, the tag and the release notes'
date: 2026-12-16
status: accepted
tags: ['release', 'ci', 'tooling', 'semver']
issue: '#3636'
---

# semantic-release owns the version, the tag and the release notes

This decision supersedes the version-ownership part of
`2026-12-06-supported-update-channels`. The rest of that decision — the
Obtainium channel, the signed DNF repository, the staging and rollback
procedure — still stands.

## Context

The repository had two candidates for the release decision and no authority.

`.github/workflows/release.yml` accepted a `v*` tag and delegated the version
parsing, the prerelease classification, the Android `versionCode` lookup, the
monotonic-history validation, the MSI-safe package version, the Debian/RPM
prerelease conversion and the release-manifest rendering to
`scripts/release_version.py`. The script was the only SemVer parser in the tree,
and it was owned by the workflow that consumed the tag — so the tag was both the
input and the output of the release decision.

Issue #3584 proposed a second owner alongside it: a custom release-label policy
(`release:major/minor/patch`) and a custom version allocator. Two authorities over
the same decision cannot agree; the disagreement surfaces as a release that is
tagged `0.3.0` but described as a patch, or as a tag that no allocator approved.

The history does not need such a policy. Merged `main` commits already use
Conventional Commit subjects (`feat(i18n): …`, `fix(backup): …`), because the
repository squash-merges. A maintained analyzer can read those subjects directly,
so the release rule can be a documented convention rather than a new label
vocabulary that contributors would have to learn and maintain separately.

The toolchain has to exist for that. The repository is a Kotlin Multiplatform
project with a Python toolchain and no Node toolchain at all; the release
automation needs one, pinned.

## Decision

**semantic-release is the only owner of the SemVer calculation, the release notes,
the Git tag and the GitHub Release draft.**

The release rules are:

| Commit | Bump |
|---|---|
| `feat:` | minor |
| `fix:` | patch |
| `perf:` | patch |
| `BREAKING CHANGE:` footer | major |
| everything else (`docs:`, `chore:`, `refactor:`, `test:`, `ci:`, `build:`) | no release |

The rules are configured in `.releaserc.json` as the `angular` commit-analyzer
preset plus the explicit `feat`/`fix`/`perf`/`breaking` entries above, so the
configured policy is the policy the analyzer applies — the configuration file is
the source of truth, not a comment next to it.

The release branches are `main` only. `dev`, feature branches, hotfix branches,
pull requests and manual validation runs never publish a stable release.
`tagFormat` is `v${version}`.

`@semantic-release/github` creates the release with `draftRelease: true`. The
issue and pull-request comments are disabled, so the release job needs no
permission beyond writing the tag and the release. `@semantic-release/changelog`
and `@semantic-release/git` are deliberately absent: the GitHub Release notes are
the canonical changelog, and a generated file plus a generated commit is a second
artifact nobody asked for.

The previous stable release is the highest stable `v*` tag of the branch, so the
version range is always "everything since the last release", never "everything
since some tag a human remembered". In this repository the tags were created
by hand and not by semantic-release, so which of them the first automatic
release counts from was measured with the real tool rather than assumed: the
answer is the last stable tag `v0.2.2`, and the measurement is written down in
`docs/how-to/release.md`. A repository with no release yet bootstraps at
`1.0.0`; that is a documented rule, not an empty range that silently produces
`0.0.1`.

Prerelease tags are excluded from the range calculation: `v0.2.2-rc.7` does not
make the next stable release `0.2.3`. `semantic-release` finds the latest stable
version itself, and the test suite drives the real analyzer over throwaway git
fixtures to prove it.

The semantic-release workflow is **reusable**, and the production runs of it are
started by `.github/workflows/ci.yml`: a job that `needs: [ci-gate]`, that
exists only on a push to `main`, and that calls the reusable workflow with
`publish: true`. CI is therefore the single source of the "this commit is
green" verdict, and the release workflow has no second opinion of its own: it
does not poll for a workflow run, does not compare run ids and does not
re-derive the verdict.

Inside a called workflow the `github` context is the caller's, so `github.sha`
is the commit the gate verified. The workflow checks out that exact SHA, not
the branch tip, so a release is never computed from a commit that CI never
saw. It also checks that the SHA is still `main`'s tip — immediately before the
tag is pushed — and refuses a stale commit rather than switching to a newer
one. That window is not closed: the two checks and the tag push are sequential
steps, GitHub has no compare-and-create for a tag, and the residual seconds
between the last check and the push are a property of the repository, not a bug
in the workflow. What survives the window is that the tag points at the commit
CI verified. Concurrency is serialized per ref, and the analyzer is idempotent:
a retry of the same source commit finds the existing tag and allocates no second
version.

The tag is pushed with a narrowly scoped GitHub App installation token
(`actions/create-github-app-token`), not with `GITHUB_TOKEN`, because a tag push
made with `GITHUB_TOKEN` does not start another workflow — the release workflow
would never see the tag it is supposed to publish.

`semantic-release --dry-run --no-ci` is the non-publishing validation mode. It
analyzes the commits and prints the version and the notes, and it pushes no tag
and creates no release. It is the **only** mode a manual run can reach:
`workflow_dispatch` has no input that turns it into a publication, so the
manual path never holds the App token and never writes.

The Node toolchain is pinned in `mise.toml` (Node 26.15.0) and the dependencies
are exact-pinned in `package-lock.json`, installed with `npm ci`. There is no
general Node application layer: `package.json` exists only to pin the release
tooling.

## Rationale

One authority is smaller than two. The custom label policy of #3584 would have
to be taught to contributors, kept in sync with the analyzer, and defended in
review; the Conventional Commit convention is already the de-facto convention
of the merged history, so the policy becomes a reading of what the repository
already does.

The maintained tool was chosen over a hand-written parser because the parser was
the problem. `scripts/release_version.py` grew a prerelease classifier, a
history walker and a manifest renderer, and every one of those was a place where
the released version and the announced version could disagree. semantic-release
computes the version and the notes from the same commit range by construction.

The exact-SHA CI gate is what makes the tag trustworthy. A release computed from
a branch tip that advanced past the tested commit would ship a version nobody
tested; requiring the CI run for that exact SHA removes the question. The
containment check in `main` adds the second half: the commit must still be part
of the production branch, so a commit that was force-pushed out of `main` cannot
be released.

Containment is not freshness, and the difference is the whole point of the
second check. A commit that `main` has reached is a commit `main` may already
have moved past: while the workflow waited for CI, another merge could have
landed, and the release would then publish a version of a state the branch no
longer has. The commit a release is cut from therefore has to be `main`'s
current tip, and the check is repeated immediately before the tag is pushed, so
that the window between the last check and the tag is as small as it can be. A
stale run ends without a tag and without a release; the next push computes the
version from the commits since the last tag, so the stale commit is released as
part of that version instead of being lost.

The CI verdict is not re-derived by the release. The earlier implementation
polled the workflow runs of the commit and took the one with the greatest id
as "the current run", which is a second implementation of the aggregation
CI already performs — and an incorrect one: a rerun increases `run_attempt`
without necessarily creating a new `run_id`, so the greatest id is not a
reliable name for the latest attempt. Asking the pipeline that owns the
verdict removes the question instead of answering it better. The caller
already knows the answer — the gate succeeded, or the release job would not
have started — and the SHA it hands over is the SHA the gate judged.

The reusable workflow is the shape that makes this exact. A called workflow
inherits the caller's `github` context, so the released SHA is the verified
one by construction; and `uses: ./.github/workflows/semantic-release.yml`
resolves to the workflow file in the caller's commit, not to the current tip
of `main`, so the release is computed from the state CI tested.

The App token is preferred over a personal access token because a PAT is a
credential with the whole account's reach, while the App has exactly the
repository permissions it was granted — contents write for the tag, and the
releases scope for the draft. It is also the only one of the two whose tag push
reliably triggers the downstream workflow.

`draftRelease: true` is not a convenience. The release publisher has real
production checks to run — signed packages, a staged and smoked DNF repository,
a rollback path — and a release that is public before those checks would expose
an unverified artifact. Drafting the release makes "public" a decision the
publisher makes at the end.

## Consequences

- `scripts/release_version.py` and its test are gone; the SemVer authority is
  `semantic-release` and nothing else. See
  `docs/decisions/2026-12-16-the-android-version-code-comes-from-the-commit-count.md`
  for what remains of the script's work.
- The release policy is executable, not only documented: `scripts/tests/test_release_policy.py`
  drives the real analyzer over throwaway git repositories and asserts the bump
  for each commit type, the breaking-change footer, the ignored types, the
  bootstrap case, the no-release range, the prerelease exclusion, the branch
  restriction and the idempotency of a retry.
- Contributors learn one convention. The commit types that trigger a release are
  documented in `docs/how-to/release.md`, and the PR-title check (#3639)
  enforces the same grammar before merge — inside the gate that blocks the
  merge, so a malformed title cannot silently disappear from the notes (ADR
  `docs/decisions/2026-12-18-the-pr-title-check-is-part-of-the-merge-gate.md`).
- The two workflows are pinned by tests as well. `scripts/tests/test_semantic_release_workflow.py`
  asserts that the release workflow is reusable and has no CI polling of its
  own, that the production caller in `ci.yml` needs the `ci-gate` job and runs
  only on a push to `main`, that the commit is contained in `main` and is
  `main`'s tip, that the tag is pushed with the App token and that the dry run
  publishes nothing. It also runs the publisher's verdict step against a
  controlled `gh` answer: an old success does not pass for a newer failure, a
  missing, unfinished, cancelled or failed check does not pass, a check of
  another SHA does not pass, and an API that cannot answer does not release.
  `scripts/tests/test_pr_title_check.py` runs the real linter over the
  examples the convention names — `feat`, `fix`, `perf`, `docs`, `chore` and a
  breaking change pass, a title that is not a Conventional Commit fails with a
  message that says why.
- The version of the *next* release is not known before the release commits are
  merged. That is inherent to deriving the version from the commits, and it is
  why the Android `versionCode` is derived from the commit count rather than
  from the version.
- A GitHub App must exist in the repository and be installed on it, with its ID
  in the `RELEASE_APP_ID` variable and its private key in the `RELEASE_APP_PRIVATE_KEY`
  secret. Until then, the semantic-release workflow fails closed.
- The first release after this change is not fixed before it happens: the
  version is computed from the commits that are on `main` when the release
  runs. The base is known — the last stable tag `v0.2.2` — and the
  measurement of 2026-12-17 (`main` at `107a5a05`, 1296 commits since that tag,
  a minor release) yields `0.3.0`. That is a measurement of that day, not a
  promise about the next one.
- The production automation is **not** switched on by this decision. It waits
  for the tag ruleset that refuses a hand-pushed `v*` tag, for the release App
  and for the environment secrets — see
  `docs/decisions/2026-12-17-the-production-release-stays-blocked-until-the-tag-baseline-is-audited.md`.

## Links

- Issue #3636, #3639; parent #3584; epic #3576
- `.github/workflows/semantic-release.yml`
- `.releaserc.json`, `package.json`, `package-lock.json`, `mise.toml`
- `scripts/tests/test_release_policy.py`
- `scripts/tests/test_semantic_release_workflow.py`
- `scripts/tests/test_pr_title_check.py`
- `docs/how-to/release.md`
- `docs/decisions/2026-12-16-the-release-pipeline-is-scoped-by-environments.md`
