# Release

How a release of Singularity Todo is decided, built, signed and published — and
who is allowed to touch what while it happens.

The short version: **one authority decides the version, one workflow publishes it,
and nothing else may.** semantic-release owns the version, the tag and the release
notes; `.github/workflows/release.yml` owns the packages, the signatures and the
publication. A job that builds cannot publish, and a job that publishes cannot
build.

## The pipeline

```
  push to main
        │
        ▼
  ci.yml ── the lanes (static, tests, concurrency, android, …)
        │
        ▼
  ci-gate ── the ONE verdict: "CI gate"
        │  (the release job needs it, and exists only on a push to main)
        ▼
  semantic-release.yml (reusable) ── main's tip? ── no ──► stop
        │ yes
        ▼
  tag v1.2.3  +  DRAFT GitHub Release (with the generated notes)
        │
        ▼  (the tag push starts the publisher — see "The token" below)
  release.yml ── meta ── android ── desktop (deb, rpm)
        │              (production: tag push only — each signed job names
        │               its own signing environment)
        ▼
  publish: attach the artifacts to THAT draft → sign and stage the DNF
        repository → smoke it over HTTPS → publish the draft
        (twice on the way: before the production promotion and before the
         draft is published, it asks whether this release is still current)

  workflow_dispatch (a manual run) ── meta ── android-dry-run
        (no environment, no signing credential, unsigned artifacts,
         nothing published)

  workflow_dispatch (a manual run) ── dry-run
        semantic-release-dry-run.yml (its own workflow): the version and the
        notes the next release would have, written nowhere
```

There is one chain and one chain only. The push to `main` starts `ci.yml`; the
`CI gate` job of that run is the verdict; the release job of the same run calls
`semantic-release.yml` as a **reusable workflow** — the version, the tag and the
draft come from there. The tag push starts `release.yml`, which builds and
verifies the artifacts, attaches them to the draft that semantic-release created,
and publishes that same draft at the very end.

**CI is the single source of the verdict.** The release workflow does not ask
GitHub whether CI passed: it is *called by* the workflow that made CI pass, and
the SHA it releases is the SHA the caller verified. There is no polling loop and
no second opinion that could disagree with the first.

Neither workflow creates a release on its own: the publisher never creates a draft
(it would race the notes) and never deletes one.

**The publisher waits for that draft.** semantic-release creates the tag first
and the draft second, so the tag-triggered run can arrive before the draft
exists. The wait is bounded, and a draft that does not appear is a failure —
not a reason to create a second release. The wait is asked with a credential
that can *see* a draft: GitHub shows a draft release only to a credential with
push access, so the read-only `meta` job cannot see it at all and asks once
(`--check`) instead of waiting for it. The question has one implementation —
`scripts/release/wait-for-release-draft.sh` — and both jobs ask it in the way
their credentials allow.

The draft is looked for in the **list** of the releases and not in the release
of the tag: the endpoint `GET /repos/{owner}/{repo}/releases/tags/{tag}`
answers for the published releases only, so a draft is not there — not even for
a credential with push access (ADR
`2026-12-25-the-draft-is-looked-for-in-the-list-of-the-releases`).

**The publisher asks twice whether this release is still the current one.** The
tag is checked in `meta`, in the first minutes of the run. The builds, the
staging tree, the smoke and the production publish take long enough for a newer
release tag to appear on `main` in the meantime, and a release that a newer
release has superseded must not be published. So the publisher asks again at
two control points: right before the tested repository is promoted to
production, and right before the draft is published. Both questions are asked
of `scripts/release/release-versions.sh --check-latest-release`, against `main`
and the tags fetched from the remote at that moment — the state of the
checkout is not evidence, and a state that cannot be read is a refusal, not a
pass. If the last question is refused, the production repository is rolled back
to the tree it had before this run, the rollback is confirmed over HTTPS, and
the release stays a draft.

**The production tree is replaced by the tested tree.** The promotion puts the
repository that the staging smoke installed from into `gh-pages` as a
replacement, not as a merge: `createrepo_c` names its metadata files after
the content it writes, so every release writes its metadata under new names,
and a merge would leave the metadata of the previous release next to the new
one. The tree that goes live would then be neither the tested tree nor a tree
the metadata describes. The replacement is
`scripts/release/rpm_repository.py promote-repository`, and the `diff -r`
that follows it proves that the live tree is the tested tree (ADR
`2026-12-25-the-production-repository-is-replaced-and-not-merged`).

## The commit convention

Ordinary feature pull requests are merged with a **squash**, so the pull
request title becomes the commit subject on `dev` — and the commit subject is
what the release notes and the version bump are computed from. The title is
therefore part of the release contract, and the `Conventional Commit title` job of
CI checks it before the merge — inside the gate that blocks the merge.

The **promotion** pull request (`dev` → `main`) is the one exception: it
is merged with a **merge commit**, and its subject is fixed by the promotion
contract rather than taken from the title. The reason and the whole contract
are in "The promotion: dev into main" below.

The grammar is [Conventional Commits](https://www.conventionalcommits.org/):

```
<type>(<scope>): <description>
```

| Type | Release | Example |
|---|---|---|
| `feat` | minor | `feat(notes): add a tag-group picker` |
| `fix` | patch | `fix(backup): keep the archive when the sync fails` |
| `perf` | patch | `perf(query): index the reminder lookup` |
| `BREAKING CHANGE:` footer | major | `feat(sync)!: drop the v1 endpoint` |
| anything else (`docs`, `chore`, `refactor`, `test`, `ci`, `build`, `style`) | none | `docs(adr): record the release decision` |
| `revert` | none | `Revert "feat(notes): add the thing"` |

The scope is optional and free-form. A breaking change is either a `!` after the
type/scope, a `BREAKING CHANGE:` footer, or both.

**A revert releases nothing.** A revert undoes a change that is already
released: it is not a new feature, a new fix and a new performance change, so
the policy gives it no release. The rule is explicit, because the analyzer
would otherwise fall back to its built-in rules — and the built-in rules know a
revert as a patch release. A revert that carries a `BREAKING CHANGE:` footer
is still a major release: it removes a public contract.

The check runs with read-only permissions and no secrets, so it also runs for pull
requests from forks. It changes nothing: no commit, no label, no tag, no version
file.

## The promotion: dev into main

`dev` is the integration branch and the default branch; `main` is the
production/release branch. The move between them is a reviewed pull request
with head `dev` and base `main`, and it is merged with a **merge
commit**.

**Why a merge commit and not a squash.** A squash merge puts one new commit on
`main` and leaves the commits of `dev` outside it; a rebase merge rewrites
them. A merge commit keeps the `dev` tip as a parent, and that is what makes
the next promotion readable:

- the second promotion carries only what was added to `dev` after the first
  one — it does not re-present the work that was promoted before;
- the release notes of the next release mention the promoted work once, not
  twice, and the version is computed from the commits themselves;
- `dev` stays where it is: it is never reset, rebased, force-pushed,
  recreated or deleted to make a promotion work.

The merge methods of the repository are **not** changed by this: GitHub still
allows a merge commit, a squash and a rebase for every pull request, because
the merge method of the *promotion* is a property of the promotion, not a
repository-wide switch. The recipes below choose the merge commit explicitly,
and nothing else in the repository merges a promotion.

**The contract.**

| What | The value |
|---|---|
| The pull request | head `dev`, base `main` |
| The merge method | a merge commit (`gh pr merge --merge`) — never `--squash`, never `--rebase` |
| The subject | `chore: merge dev into main` |
| The body | what the merge is, and that the `dev` tip is a parent of it |
| The branch | `dev` stays; no `--delete-branch`, and the repository does not delete merged branches (`delete_branch_on_merge` is `false`) |
| The title of the pull request | `chore(release): promote dev to main` — a Conventional Commit, so the title check is satisfied, but **not** a release input |

The subject is a **chore** on purpose. The pinned
`@semantic-release/commit-analyzer` reads it as "this commit releases nothing",
and the release notes generator leaves it out: a promotion adds no entry to
the notes of the release it produced, and the notes of the next release
mention the promoted work exactly once. Both facts are proved against the
pinned semantic-release in `scripts/tests/test_release_policy.py` (the
`PromotionPolicyTest` class), and the ancestry of two consecutive
promotions is proved against real git in
`scripts/tests/test_release_promote.py`.

The subject is fixed in one place — `scripts/release/promote.py` — and the
recipes call that script. There is no second copy of the subject, and no
second parser of Conventional Commits: the title of an ordinary pull request
is still linted by commitlint, in the `Conventional Commit title` job of CI.

**The operator sequence.**

```bash
just release-promote            # preflight, then create (or show) the dev -> main PR
                                #   — it never merges anything
just release-promote-merge 42   # merge it: merge commit, the fixed subject,
                                #   after a confirmation — it never deletes dev
just release-watch 123456       # follow the run the merge started
just release-status             # or: read the state of the pipeline
just release-dry-run            # or: the version and the notes, published nowhere
just release-build-dry-run 1.2.3 # or: the packages of a version, published nowhere
```

`just release-promote` refuses when the working tree is dirty, when
`origin/main` carries commits that `origin/dev` does not (the promotion
would drop them), when `gh` is not authenticated, or when another pull
request into `main` is already open. `just release-promote-merge` refuses
a pull request that is not the promotion (another head, another base, another
repository, not open), a pull request whose required checks are not all green
— the contexts are read from the branch protection of `main`, not written
down in the script — **and** a pull request with a red check outside that
list: every check run of the head commit has to be green, and there is no
exception for a lane. A Maestro shard judges itself with the cause registry
(`scripts/ci/check-maestro-shard.py`), so a failure inside the accepted debt
floor leaves the shard green and a regression leaves it red. It asks before
it merges. The unattended form is `just release-promote-merge 42 --yes`.

The E2E lane runs on every pull request into `main` (the `run-maestro` label
is gone — ADR
`docs/decisions/2026-12-24-the-promotion-refuses-every-red-job.md`),
so the promotion pull request carries a Maestro verdict of its own. A
promotion without one is a promotion that cannot be merged: `main` demands
`maestro-results`.

**The same thing in the UI.** Open the pull request from `dev` into `main`,
wait for the checks, and use the **Create a merge commit** button — not
"Squash and merge" and not "Rebase and merge". GitHub writes the subject of a
merge commit itself ("Merge pull request #N from gazon1/dev"), and that subject
is a chore for the release policy too: it releases nothing and adds no entry
to the notes. To get the exact subject of the contract, paste it into the
merge box: the subject `chore: merge dev into main` and the body the
script carries. The merge box is the only place the subject can be set in the
UI, and the result is read back with
`git log -1 --format=%s main` (the subject) and
`gh pr view 42 --json mergeCommit` (the commit the merge produced).

**How to verify a promotion.** After the merge:

```bash
git fetch origin
git merge-base --is-ancestor origin/dev origin/main && echo "dev is an ancestor of main"
git rev-parse origin/dev origin/main      # both are there: dev was not moved or deleted
git log --oneline origin/main..origin/dev # empty: nothing is left to promote
```

**What a promotion does not do.** It does not create a tag, a release or a
version: the push to `main` starts the CI gate, and only a green gate
for that exact commit lets semantic-release allocate the version. It does not
delete `dev`, and it does not merge anything else. A failed release is
recovered the way "When a release fails halfway" below describes — the draft
belongs to semantic-release, and a retry reuses it.

## The release policy

The policy lives in `.releaserc.json`, and only there:

The rules themselves are the `releaseRules` of that file, and nothing else
recomputes them:

| Commit type | Release |
|---|---|
| `feat` | minor |
| `fix`, `perf` | patch |
| a breaking change — `!` after the type, or a `BREAKING CHANGE:` footer | major |
| `revert`, `docs`, `chore`, `refactor`, `test`, `ci`, `build`, `style` | none |

The table in **The commit convention** is the same rule set written in the
grammar of a pull request title, because it is the same rule set: the title
check and the release analyzer read one grammar, and `.releaserc.json` is
where that grammar is written down.

| Setting | Value | Why |
|---|---|---|
| `branches` | `["main"]` | Only `main` publishes. A feature branch, a hotfix branch, a pull request and a manual run never allocate a version. |
| `tagFormat` | `v${version}` | The tag of a release is `v` + the SemVer version. |
| `commit-analyzer` | `angular` preset plus the rules above | One grammar, one rule set — the same one the PR title check uses. |
| `scripts/release/semantic-release-notes-limit.cjs` | local plugin | The notes are the GitHub Release body. The plugin writes the notes of `@semantic-release/release-notes-generator` and cuts the body at the limit GitHub puts on it. |
| `@semantic-release/github` | `draftRelease: true` | The draft is created with the notes and published by the publisher, after the artifacts are verified. |
| comments and labels | off | The release job needs no pull-request write permission. |
| `@semantic-release/changelog`, `@semantic-release/git` | **not used** | The GitHub Release is the changelog. There is no generated file and no commit that writes one. |

**The body of the release is cut at the limit GitHub puts on it.** GitHub
refuses a release body longer than 125000 characters, and the refusal is a
failure of the publication: the draft is never created, and the publisher then
waits for a draft that does not exist. A release that carries thousands of
commits writes such a body — the notes of the 2081 commits between `v0.2.2` and
`v0.3.0` are longer than that — so the body is cut by
`scripts/release/semantic-release-notes-limit.cjs`, at a line boundary, and the
cut says in the body that the whole list of the commits is in the compare link.
The notes themselves are not shortened: the commits are still analysed, still
counted and still listed, and only the body that GitHub reads is cut.

The cut is a `generateNotes` step — the step that writes the notes — and not a
`prepare` step: semantic-release hands every plugin a copy of the context, so
a step that shortens `context.nextRelease.notes` shortens its own copy and
nothing else. The plugin is therefore the only writer of the notes, and the
standard generator is not a step of the configuration: the notes of two
`generateNotes` steps are joined together.

**The previous release** is the highest **stable** tag. A release candidate
(`v0.2.3-rc.7`) is not a stable release: it does not move the version forward, so
the release that follows a candidate series is the stable `0.2.3`, not `0.2.4`.

**The first release** of a history with no tag at all is `1.0.0` — a repository that
has never released does not start at `0.0.1`. This repository is not in that
situation: it has twelve tags, and which of them the first automatic release
counts from is a fact about the history, not a rule that may be assumed. That
fact was read with the real tool — see **The bootstrap** below.

**One commit, one version.** The version is computed from the commits since the
last release, so a retry of the same commit computes the same version; if the tag
is already there, there is nothing to release. The workflow serialises on the
branch (`concurrency: semantic-release-<ref>`), so two runs cannot allocate a
version at the same time.

**Only the tip of `main`.** The commit a release is cut from has to be `main`'s
current tip — not merely a commit `main` has reached. `main` moves on while the
workflow waits for CI, and a version cut from a commit the branch has already
moved past is a version of a state that no longer exists. The check is made
twice: when the workflow starts, and again immediately before the tag is
pushed, so that the window between the last check and the tag is as small as
this workflow can make it.

**That window is not zero, and nothing in this repository closes it.** The two
checks and the tag push are three sequential steps, not one atomic act:
semantic-release creates the tag at the commit that is checked out — the SHA CI
verified — and pushes it with `git push --tags`, an unconditional update of a
ref. There is no GitHub primitive that says "create this tag only while `main`
still points at this commit": the REST API can create a tag from a branch name,
but that tags `main`'s *current* tip — a different commit, which is a worse race
rather than a closed one — and `git push --force-with-lease` leases the ref that
is written (the tag), not the branch that is read. The window is a few seconds
wide, because the analysis of the commits and the generation of the notes
happen inside it.

The workflow narrows it as far as it can: the App token is minted *before* the
two checks, so that minting is not part of the window, and the last check is the
step right before the release starts. Closing the window completely would mean
changing the repository's merge policy — `main` must not advance while a
release is in flight — and that is an operator's decision, not something a
workflow may decide for itself. **The residual limitation is therefore part of
the architecture, not a defect to be fixed later.** What survives it is the part
that matters: the tag points at the commit CI verified, and the publisher
refuses to publish a tag whose commit has no green `CI gate` of its own.

A stale run does not switch itself to the newer commit: it ends, without a tag
and without a release. The next push to `main` runs the workflow again, and that
run computes the version from the commits since the last tag — the stale commit
included, so nothing is lost by the refusal.

**The CI gate is the only verdict.** There is no second mechanism that decides
whether a commit is green, and there never will be one. The release job of
`ci.yml` is a job that `needs: [ci-gate]`: it exists only on a push to `main`,
and it exists only after the gate of that exact run succeeded. Inside the
called workflow the `github` context is the caller's, so `github.sha` is the
commit the gate verified — the SHA the release is cut from is the SHA CI
tested, by construction rather than by comparison.

**The release job says `always()`, and it still waits for the gate.** A push to
`main` skips the pull-request lanes (`detekt`, `toolchain`, `quick`,
`pr-title`), and GitHub propagates a skip through the `needs` graph: a job
whose ancestor was skipped is skipped too unless its own condition says
`always()`. The gate escapes those skips with its own `always()`; the release
job has to do the same, or it inherits the skip of lanes it never sees and
never runs — with the gate green next to it. That is not a softening of the
verdict: the condition is `always() && !cancelled() && needs.ci-gate.result ==
'success'`, so a red gate still publishes nothing, and `always()` alone would
have published from a red gate. ADR
`2026-12-24-the-release-job-survives-the-skipped-lanes.md`.

The gate itself is one job with the stable check name `CI gate`. It runs with
`if: always()` — a gate that only runs when everything else succeeded would
say nothing at all when something failed — and it aggregates the lanes with
`re-actors/alls-green`, pinned to the commit of its release. The aggregation
is a rule, not a comment: a job that had to succeed and did not fails the gate,
a job the event's policy allows to be skipped and was skipped passes, and a
cancellation is not a failure. Which jobs the event allows to skip is written
down in the gate itself, per event and per branch: a pull request to `dev`
proves the fast lane, a pull request to `main` proves everything but the fast
lane, and a push to `main` — the release-critical post-merge gate — proves
`static`, `tests`, `concurrency` and `android`, none of which may be skipped.
The `changes` job is never skippable: it decides which lanes apply, so a gate
that could not read it could not judge the others. The Allure publication is
advisory — it runs, and its failure is visible, but it is not part of the
verdict and is not a job the gate waits for.

**The publisher checks the same gate, independently.** `release.yml` does not
trust the pipeline that produced the tag: it reads the check runs of the
tagged commit through the Checks API and requires exactly one check named
`CI gate`, made by GitHub Actions, for that exact SHA, concluded `success`.
The read is scoped to the commit and filtered to the latest attempt, so an old
success cannot stand next to a newer failure. A missing check, an ambiguous
check, an unfinished check, a check of another commit and an API that did not
answer are all refusals: the publisher publishes nothing. This is a second
line of defence, not a second version authority — it decides nothing about
what the release is called.

**The version is strict SemVer 2.0.0.** The publisher holds the tag to it: the
core is three numbers without leading zeros, a prerelease is a dot-separated
list of non-empty identifiers, a numeric prerelease identifier has no leading
zero either, and build metadata (`1.2.3+meta`) is refused outright — this
pipeline publishes one version per release, and the formats it writes (APK, Deb,
RPM) have no place for it. A tag that is not a strict SemVer version stops the
release before a build ever sees it.

**The publisher proves the same thing about the tag.** The release it is about
to build has to be the release `main` points at: the tagged commit has to be
contained in `main`, and no newer release tag may point at a commit that comes
after it. This is deliberately not "the tagged commit is `main`'s tip" — `main`
advances after the tag is pushed, and failing the build of a tag that was correct
when it was created would strand its draft forever. What must not happen is
publishing a release that a newer release has already superseded.

None of this is a description — it is a gate. `the release policy is the one
semantic-release applies` runs the real semantic-release over throwaway
repositories, one per rule, and reads the workflow files that apply the policy:
that the release is called by the CI pipeline and only after the `ci-gate` job,
that the commit is contained in `main` and is `main`'s tip, that the release
workflow contains no CI polling of its own, that the publisher reads the latest
`CI gate` check run of the exact SHA, that the tag is pushed with the App
token, and that a pull request title is accepted or refused with a message that
says why. The gate steps themselves are run against a real git repository and a
controlled `gh` answer, so the rules above are proved by the workflow that
applies them and not by a copy of them. A rule that is edited away fails the
build instead of quietly changing what a release is.

The corpus that selects this check is the release toolchain itself:
`package.json`, `package-lock.json`, `.releaserc.json`, `mise.toml`, the two
release workflows and the policy tests. It is not part of the `scripts` or the
`gates` corpus, and the check lives inside the `static` job — so the corpus
selects the `static` lane on its own. A pull request that changes only the
release toolchain therefore runs the release-policy check instead of skipping
it, which matters because a pull request to `dev` is allowed to skip the
`static` lane in general: the rule that guards the release cannot be the rule
that a skip allowance takes away.

## The bootstrap: the tag the first automatic release counts from

The `v*` tags of this repository were created by hand, one per release attempt.
Nothing in this pipeline deletes, moves or rewrites them: the pipeline reads
them and leaves them alone. These are the twelve of them:

| Tag | Kind | In `config/docs/releases-snapshot.json` |
|---|---|---|
| `v0.1.0` | stable | no release — the meta gate rejected it |
| `v0.2.0` | stable | no release — the meta gate rejected it |
| `v0.2.1` | stable | draft |
| `v0.2.1-rc.1` | candidate | draft |
| `v0.2.2` | stable | **published** |
| `v0.2.3-rc.1` | candidate | draft |
| `v0.2.3-rc.2` | candidate | no release — the run produced nothing |
| `v0.2.3-rc.3` … `v0.2.3-rc.6` | candidates | draft |
| `v0.2.3-rc.7` | candidate | **published** (prerelease) |

All twelve are inside `main`'s history, and all twelve are described in
`config/docs/releases-snapshot.json`, each with its state. The gate
`scripts/check-release-tags.py` compares the snapshot with the `v*` tags of
the checkout it runs in: a tag the history has and the snapshot does not
describe is a finding, so the inventory cannot silently fall behind the
history.

The base the first automatic release counts from is the **highest stable** tag:
`v0.2.2`. The candidate series `v0.2.3-rc.1 … rc.7` does not move the version
forward — a candidate is not a stable release, and the stable `0.2.3` was never
published — so the count continues from `0.2.2`, and the release that follows
the candidates is the stable `0.2.3`.

This was not assumed; it was measured, with the real tool over the real history.
A dry run of `semantic-release --dry-run --no-ci` against a clone of `main` at
its tip of that day (`107a5a056dca4c54dd9258c0583c626ce41a563f`, 2026-12-17)
said:

```
Found git tag v0.2.2 associated with version 0.2.2 on branch main
Found 1296 commits since last release
Analysis of 1296 commits complete: minor release
The next release version is 0.3.0
```

So on that day the first automatic release would have been `0.3.0`. **That is a
measurement, not a fixed version.** The version is computed from the commits
that are on `main` when the release happens, so the number above describes that
day's history and promises nothing about the next one. What the analysis does
establish is the *base*: the release after this one counts from `v0.2.2`, and it
lands above every version that was published before it.

`config/docs/releases-snapshot.json` is the inventory of those tags, not the
source of the version. The baseline is read from git, and the test suite reads
it from git as well:
`scripts/tests/test_release_policy.py` refuses a checkout whose published tags
have gone missing, points a tag out of `main`'s history, or whose next version
would not be above every published version.

**A base that the inventory disproves is corrected in the inventory, never in
the history.** The tags and the releases of this repository are not rewritten:
they are what the users have, and a version that was published cannot be
unpublished. So if the measurement of the base and the inventory disagree, the
procedure is: re-measure with the real tool over the real history (the dry run
below), fix the *record* — the snapshot, this document, and the tests that read
it — and let the next release count from the corrected base. A wrong base is
not corrected by moving a tag; it is corrected by writing down what the history
actually says.

The audit of this baseline is issue #3640, and it is not finished — see **What
is still open**. The reasoning behind the blockers is in
`docs/decisions/2026-12-17-the-production-release-stays-blocked-until-the-tag-baseline-is-audited.md`.

## The Android version code

Android does not compare version names — it compares integers. The version code of a
release is derived from the commit it was cut from:

```
version_code = 10_000_000 + (number of commits reachable from the release commit)
```

The offset is calibrated, not arbitrary: every version code this repository has
actually issued is below 10,000,000. The audit of the real releases — the
published `v0.2.2` (`2002`) and `v0.2.3-rc.7` (`2008`), and the drafts
`v0.2.1-rc.1` (`2001`), `v0.2.1` (`2001`), `v0.2.3-rc.1` (`2003` through
`v0.2.3-rc.6` (`2007`)) — reads the codes out of the `MANIFEST.txt` each
release carries and out of the APKs themselves. The highest is `2008`, so every
code derived from the history is above every code ever issued, and an update
always installs over the APK a user already has. The result is far below
Android's documented maximum of 2,100,000,000.

The commit count is what makes it monotonic without a file to advance: a commit's
reachable set contains its ancestors', so a later release commit always counts
more than an earlier one, and the same commit always counts the same. Two
releases cut from **different** commits can therefore never claim the same code,
and a retry cannot change it.

The publisher proves this before it builds anything: every earlier tag on `main`
must own a **lower** code than the new one, or the release stops.

One equality is allowed, and it is the transition the release process needs: a
prerelease and the stable version cut from the **same** commit own the same
code, because the code comes from the commit. The stable release of a prerelease
is a normal release, not a reuse of a code — without it a user on the RC could
not update. The exception is proven by the commits, not by the tag names: both
tags must name the same commit and the same version. Every other equality — two
stable releases, two prereleases, or a prerelease of another version — is a
collision and stops the release.

'Earlier' means every release tag that is already in `main`'s history — except
the tag of the release being built. semantic-release pushes that tag before the
publisher starts, so it is already there when the check runs, and comparing the
new code with itself would fail every normal release. The tag is therefore
excluded by name, and only by name: every other tag — a prerelease of another
series included — stays in the set.

## The permissions matrix

Least privilege is a property of the file, not of a convention. Every job below
declares the permissions it needs, and the workflow declares `contents: read` as
the default for everything that does not say otherwise.

| Workflow | Job | `permissions` | Environment | Secrets it can read | What it may do |
|---|---|---|---|---|---|
| `ci.yml` | `release` | `contents: read` | — | the App key, passed to the called workflow | call the release workflow after the gate |
| `semantic-release-dry-run.yml` | `dry-run` | `contents: write` | — | **none** | run the release policy as a rehearsal, with the token of the run |
| `semantic-release.yml` | `release` | `contents: read` (the workflow's own; its only caller grants the same) | — | none (the App token is minted before the checkout and IS the credential of the checkout) | read the history, push the tag, create the draft |
| `release.yml` | `meta` | `checks: read`, `contents: read` | — | **none** | read the tag, compute the version facts, check that the tag is on `main` and that the `CI gate` of this SHA is green, and ask once what the release of the tag is |
| `release.yml` | `android` | `contents: read` | `android-signing` | `ANDROID_KEYSTORE_*`, `GOOGLE_CLIENT_ID` | build and verify the APK, sign it — a tag push only |
| `release.yml` | `android-dry-run` | `contents: read` | — | `GOOGLE_CLIENT_ID` | build the same APK and verify its identity, unsigned — a manual run only |
| `release.yml` | `desktop` | `contents: read` | — | none | build, install and smoke-test the `.deb` and the `.rpm` |
| `release.yml` | `publish` | `contents: write` | `production` | `RPM_GPG_*` | attach the artifacts, publish the draft, sign and publish the DNF repository |
| `release.yml` | `cleanup-staging` | `contents: write` | — | none | remove this run's staging tree from `gh-pages` if the publish failed |
| `ci.yml` | `pr-title` | `contents: read` | — | none | read the pull request title from the event payload and lint it |
| `ci.yml` | every job | declared per job | — | none (except where stated) | the ordinary gates |

Some things follow from the table:

- **The two paths do not share a workflow, and each one declares its own
  permission.** `semantic-release.yml` is the publication and declares
  `contents: read` — the permission its only caller (`ci.yml`) grants. The
  rehearsal is a workflow of its own (`semantic-release-dry-run.yml`) and grants
  `contents: write`. They cannot be one workflow with a switch: a called
  workflow may only narrow what its caller granted, and a called workflow that
  asks for more does not run degraded — it does not start at all (`The workflow
  is requesting 'contents: write', but is only allowed 'contents: read'`).
  The rehearsal needs the write because semantic-release verifies that its
  credential may push the tag *before* it looks at whether it is a dry run —
  a read-only token fails that check with EGITNOPERMISSION and the validation
  computes nothing. The token that reaches it is the token of the run: it
  expires with the job and it reads no secret.
- **The write is at the job, not at the workflow.** `semantic-release-dry-run.yml`
  declares `contents: read` for the workflow and `contents: write` for the
  `dry-run` job, and the job-level declaration wins. The rehearsal is the only
  path that writes, and the file that says so is the file that runs the tool:
  a workflow-level write would hand the write to every future job of that
  workflow, and the code-scanning gate treats a workflow-level write together
  with a job-level write as a finding. The same gate reads every workflow file
  on its own: a file whose job asks for `contents: write` is a finding unless
  the file itself runs a release tool — which is why the rehearsal runs
  semantic-release itself instead of calling a workflow that runs it.
- **A build job cannot publish.** `android` and `desktop` have `contents: read`
and no release environment. They cannot create a release, push a tag, attest an
  artifact or touch the package repository.
- **A signing job cannot sign with another credential.** `android` names
  `android-signing` and `publish` names `production`, so no build job can
  read the RPM key, and the RPM key cannot be used to sign an APK.
- **A dry run gets no production credential.** A manual run of `release.yml`
  starts the dry-run job only: `android-dry-run`, which names **no**
  environment at all, so the keystore and the RPM key are not readable by it. It
  builds the same APK as the production job — and the artifact is unsigned,
  because there was no key to sign it with. The signed jobs
  (`android`) and the `publish` job run for a tag push and
  for nothing else, so the credentials they hold are reachable only from the
  tag that `semantic-release` created. The rehearsal
  (`semantic-release-dry-run.yml`) runs `--dry-run --no-ci` with the
  `GITHUB_TOKEN` of the run, and it is the only mode a manual run can reach:
  the manual dispatch has no input that turns it into a publication, so it
  never holds the App token at all. The token of the
  run may write the repository, and the step proves that it did not: the tags
  and the releases are read before and after the analysis, and a difference
  fails the run.
- **Naming an environment is the grant.** The boundary between the signed build
  and the dry run is the `environment:` of a job, not a condition on a signing
  step: a job that names `android-signing` holds the production keystore even
  if none of its steps reads it. That is why the signed build and the unsigned
  build are two jobs and not one job with a conditional step, and why the
  dry-run twins name no environment at all.
- **The release waits for the gate instead of asking for a verdict.** The
  `release` job of `ci.yml` holds `contents: read` and nothing else, and it
  starts the reusable workflow only after `ci-gate` succeeded. The release
  workflow therefore cannot read a CI verdict of its own — it does not need
  `actions: read`, and it does not have it.

## The threat boundary

The pipeline runs code from the repository. The boundary is therefore:

1. **Untrusted code** — a pull request, especially from a fork. It runs in the
   `CI` workflow, which holds no production secret and no write token. The
   `pr-title` job of CI is the same: read-only, no secrets, so it runs for
   forks.
2. **Trusted code** — `main`, after review and after CI. The release workflows
   only ever run code from a tag on `main`, or from the commit of a push to
   `main` (the reusable workflow runs the file of that very commit). A pull
   request cannot start them: the tag trigger needs a tag, the release job
   needs a push to `main`, and the manual dispatch is not a source of trust
   either — `workflow_dispatch` can be started for **any ref**, and the run
   then executes the workflow file and the build scripts of that ref. A manual
   run is therefore untrusted code by another name, and it is given nothing
   that is worth stealing: the dry-run jobs hold no secret and no production
   credential. The validation of `semantic-release.yml` holds the token of the
   run, which expires with the job, reads no secret and cannot sign, attest
   or publish — and the step proves that it wrote nothing.
3. **The signing steps** — each one holds exactly one credential, in its own
   environment: the Android keystore in `android-signing`, the RPM key in
   `production`. Neither job can reach the other's key.
4. **The publish step** — the one place where a credential can change something
   outside the repository. It is a separate job, in its own environment, with
   `contents: write`, and it runs last. It holds the RPM key and nothing else.

The GitHub App that pushes the tag is a fifth, narrower identity: it can write
contents and releases, and nothing else. It has no signing key, no package
repository credential and no access to the environments.

The third-party actions these workflows run are a sixth thing on the list: they
run with the permissions of the workflow, and one of them — the one that
mints the GitHub App token — runs with the identity that may create tags and
drafts. They are therefore pinned to the commit of an upstream release, and
the release they came from is named in a comment beside the SHA. A version tag
is a promise the upstream repository may break between two runs of the
pipeline; a commit is a fact. Dependabot still proposes the updates: it reads
the SHA and the version comment and offers the next release as an ordinary
version bump.

## The environments

| Environment | Secrets | Jobs that name it |
|---|---|---|
| `android-signing` | `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD` | `android` (a tag push only) |
| `production` | `RPM_GPG_PRIVATE_KEY_BASE64`, `RPM_GPG_KEY_ID` | `publish` |

`ANDROID_CERT_FINGERPRINT` is a **variable**, not a secret: it is the fingerprint
of the signing certificate, not the certificate. It lives in the
`android-signing` environment as an environment variable and reaches the
`android` job through the `vars` context. An environment variable of that name
shadows a repository variable of the same name, so the migration does not have
to be atomic: until the environment variable exists, the repository variable is
still read.

An environment is a grant, not a label. A job that does not name an environment
cannot read that environment's secrets, whatever it runs, and each environment
here is scoped to the tag `v*` — so a workflow that runs from a branch or from
a pull request cannot deploy into it and does not see a key. One environment per
credential is the point of the split: the Android job cannot read the RPM key,
and the publisher cannot read the keystore, because they do not name the same
environment.

**Where the secrets live right now (2026-12-19).** The operator stored the
signing secrets as **repository** secrets: `ANDROID_KEYSTORE_*`,
`RPM_GPG_*`, `RELEASE_APP_ID` and `RELEASE_APP_PRIVATE_KEY` are repository
secrets, and the two environments (`android-signing`, `production`) exist and
are scoped to the tag `v*`, but they hold no secrets yet. A repository secret
is readable by *every* workflow of this repository — including a workflow file
that a pull request from a branch of this repository changes — so the boundary
above is, until the values are moved, a claim rather than a boundary. The
migration is the setup recipe below, steps 1 to 6: the environments are
created, the values are copied into them, the jobs are proved against them, and
only then are the repository copies deleted. GitHub never gives a secret value
back, so the values have to come from the operator's own store.

The protection rules are deliberately light. This repository has one maintainer, and
a required reviewer on `production` would mean nobody but that maintainer could
cut a release — including the maintainer, at an inconvenient hour. The boundary
that matters is the environment itself, plus the tag ruleset below. If the
maintainer count grows, the rule to add first is a required reviewer on
`production` — and only there, so that the build jobs keep running unattended.

## The token

The tag is pushed with a **GitHub App installation token**, not with `GITHUB_TOKEN`:
a tag pushed with `GITHUB_TOKEN` does **not** trigger another workflow, so the
release would never build itself. The token is minted by
`actions/create-github-app-token` from:

| Name | Kind | Value |
|---|---|---|
| `RELEASE_APP_ID` | repository variable **or** repository secret | the App's id |
| `RELEASE_APP_PRIVATE_KEY` | repository secret | the App's private key (PEM) |

Both storages of the App id are read: the variable first, the secret second,
so an operator who keeps the id in either place gets a working App. The
operator of this repository put it in a **secret** (2026-12-19), and the
caller of the reusable workflow hands it over explicitly, because a reusable
workflow cannot read the caller's secrets on its own.

The token is minted **before** the checkout, and it is the credential of the
checkout itself. `actions/checkout` saves the credential it was given in the
local Git configuration, and semantic-release pushes the tag to the remote of
that checkout: a checkout that happened first would leave the credential of
the workflow's own token there, and that token has `contents: read` — it cannot
create a tag at all, and a tag pushed with it does not trigger the release
workflow. So the checkout of a publication is given the App token, a
publication refuses to continue when the App token is empty, and the dry run
checks out with the token of the run.

The dry run needs a token it can verify a push with, and this is why:
semantic-release runs `verifyAuth` before it looks at `--dry-run`, and
`verifyAuth` asks the remote whether the credential may push the tag. A
read-only token fails there, and the rehearsal computes nothing. The token of
the run is the narrowest credential that satisfies the check — it expires with
the job, it reads no secret, and it is not the credential of the publication
(that one is the App token). A token that may write is a promise, and the step
keeps it: it reads the tags and the releases before and after the analysis and
fails the run on a difference.

The App needs **contents: write** (to push the tag) and **pull requests: write**
only if the success/failure comments are enabled — they are not, so it does not
need it. It must not be given the Android or RPM credentials: those belong to
the environments, which the App never names.

The private key reaches the release workflow as a **workflow secret of the
caller**: the `release` job of `ci.yml` passes `RELEASE_APP_PRIVATE_KEY`
explicitly to the reusable workflow, and no other secret is passed. A
reusable workflow cannot read the caller's secrets on its own, so the
passing is an explicit grant — the caller decides which credential the
called workflow holds.

The rehearsal passes **no secret at all**: `semantic-release-dry-run.yml` is a
workflow of its own, it runs the release tool itself, and it holds nothing but
the token of the run. It is not a caller of the reusable workflow any more, so
there is no call site that could demand the App key — and the publication still
fails closed without it: the App token step refuses an empty token, and
minting the token without the key fails. The two paths stay apart for another
reason as well: the code-scanning gate reads each workflow file on its own and
flags a job that asks for `contents: write` unless that file itself runs the
release tool — a caller that only calls a workflow that runs it is flagged.
ADR
`docs/decisions/2026-12-25-the-rehearsal-owns-the-invocation-it-makes.md`.

## The tag ruleset

**A production tag is never created by hand.** The tag is the output of the
release decision; a tag pushed by a person is a version the pipeline never
allocated. The publisher listens for such a tag — its trigger is
`on: push: tags: ["v*"]`, and a candidate such as `v0.2.3-rc.8` matches it
as well — so without a ruleset a hand-pushed tag starts the whole publisher
and ends in a public release of a version that no commit earned. The
workflows cannot close this hole themselves: they only ever create the tags
they were authorised to create.

The trigger is a **glob**, not a regular expression: GitHub matches the tags
of a push trigger with filter patterns, and a pattern written as a regular
expression means something nobody can check by reading it. The trigger is
therefore wide, and the shape of the version is decided by the one script that
owns it — `scripts/release/release-versions.sh` refuses everything that is
not a strict SemVer 2.0.0 version, in the `meta` job, which every build and
every publication needs. A tag that is not a version stops the run before a
build starts.

The ruleset is what closes it: a tag ruleset that refuses a `v*` tag whose
actor is not the release automation. **It does not exist yet.** The state of the
repository was read on 2026-12-19:

| What | State |
|---|---|
| `gh api repos/gazon1/sing/rulesets` | `[]` — there is no ruleset at all |
| `RELEASE_APP_ID` | **present** as a repository secret (not a variable) |
| `RELEASE_APP_PRIVATE_KEY` | **present** as a repository secret |
| the App itself | unknown — `gh api repos/gazon1/sing/installation` answers `401`, which is what the endpoint says to a credential that is not an App |
| `android-signing`, `production` | the environments exist and are scoped to the tag `v*`; they hold no secrets yet |

So the rule — only the release automation may create a `v*` tag — currently
exists in this document and nowhere else. **The ruleset is a precondition for
switching the production automation on, not a follow-up to it:** until it is in
place, a hand-pushed tag is a release nobody planned.

The ruleset is repository administration and is created outside the repository,
by the operator, against the real identity of the release App. This document does
not name an App id, a slug or an installation id, because the App does not exist
yet: a ruleset that names an actor that does not exist refuses every `v*` tag —
including the one the pipeline itself would push — and the failure would look
like a broken release rather than like a missing precondition. The shape of the
rule is a `creation` rule whose actor is the App installation id, with the
identity left to the operator:

```bash
# The App has to exist and be installed on the repository first: the actor of
# the rule is the installation id GitHub assigns to that installation, and it
# is only known after the installation. A rule with an actor that does not
# exist refuses every tag — the pipeline's own included.
gh api --method POST repos/gazon1/sing/rulesets \
  -f name=production-release-tags \
  -f target=tag \
  -f enforcement=active \
  --input - <<JSON
{
  "conditions": { "ref_name": { "include": ["refs/tags/v*"], "exclude": [] } },
  "rules": [
    {
      "type": "creation",
      "parameters": {
        "name": "only-the-release-automation-creates-a-release-tag",
        "actor_ids": ["<the installation id of the release App>"]
      }
    }
  ]
}
JSON
```

The rule allows exactly the App and refuses everyone else: a `creation` rule
with the App installation id as its actor permits that actor to create the tag,
and the ruleset default is to refuse the rest. The API shape above is a sketch
for the operator to check against GitHub's own tag rulesets documentation
(<https://docs.github.com/en/repositories/configuring-branches-and-merges-in-your-repository/managing-rulesets/creating-rulesets-for-repositories>)
— this repository does not create the ruleset itself, and a rule that was
written from memory would be a rule nobody had tested.

Read the rule back before trusting it:

```bash
gh api repos/gazon1/sing/rulesets --jq '.[] | {name, target, enforcement}'
```

The rule is in place when a `tag` ruleset named `production-release-tags` is
listed with `enforcement: active` and its `creation` rule names the release
App installation. The refusal is then GitHub's own: a `v*` tag pushed by a
person is refused by the server, and the publisher never sees it. This step is
repository administration — it is not a step of the pipeline, and it cannot be
run from a workflow.

## The setup a maintainer has to do once

The repository cannot do these from a file — they are repository administration.

**Secrets are write-only.** GitHub never gives the value of a secret back:
`gh secret list` shows the names, and there is no `gh secret` subcommand that
reads a value. A secret that exists only in GitHub therefore cannot be moved,
copied or recovered — it can only be *replaced* with a value the operator still
has. So the values below come from the operator's own store (the password
manager, the vault, the sealed envelope), and the old repository secrets are
deleted **last**, after the new ones are verified. A migration that fails
halfway leaves the release working with the old secrets; a migration that
deletes them first leaves it with nothing at all.

```bash
# 1. The two environments, each scoped to the tag that a release carries.
#    Both already exist (created 2026-12-19) with a deployment branch policy
#    of the tag `v*`; the commands are here for a repository that starts over.
gh api --method PUT repos/gazon1/sing/environments/android-signing \
  --input <(printf '{"deployment_branch_policy":{"protected_branches":false,"custom_branch_policies":true}}')
gh api --method PUT repos/gazon1/sing/environments/production \
  --input <(printf '{"deployment_branch_policy":{"protected_branches":false,"custom_branch_policies":true}}')
gh api --method POST repos/gazon1/sing/environments/android-signing/deployment-branch-policies \
  --input <(printf '{"name":"v*","type":"tag"}')
gh api --method POST repos/gazon1/sing/environments/production/deployment-branch-policies \
  --input <(printf '{"name":"v*","type":"tag"}')

# 2. Put each secret into the environment of its own job. The value is read
#    from the operator's store, one file per secret.
gh secret set ANDROID_KEYSTORE_BASE64 --env android-signing \
  --body "$(cat keystore.b64)"
gh secret set ANDROID_KEYSTORE_PASSWORD --env android-signing \
  --body "$(cat keystore-password.txt)"
gh secret set ANDROID_KEY_ALIAS --env android-signing \
  --body "$(cat keystore-alias.txt)"
gh secret set ANDROID_KEY_PASSWORD --env android-signing \
  --body "$(cat keystore-key-password.txt)"
gh secret set RPM_GPG_PRIVATE_KEY_BASE64 --env production \
  --body "$(cat rpm-gpg-private-key.b64)"
gh secret set RPM_GPG_KEY_ID --env production \
  --body "$(cat rpm-gpg-key-id.txt)"

# 3. The certificate fingerprint is a VARIABLE, not a secret: it is a
#    fingerprint, and a fingerprint is public.
gh variable set ANDROID_CERT_FINGERPRINT --env android-signing \
  --body "$(cat android-cert-fingerprint.txt)"

# 4. Verify the names. These are all GitHub can show — the values stay hidden.
gh secret list --env android-signing
gh secret list --env production
gh variable list --env android-signing

# 5. Verify the jobs: a dry run of release.yml builds the unsigned APK and
#    fails closed with 'secret … is not set' when a key is missing from the
#    environment it belongs to.

# 6. ONLY NOW: delete the old repository secrets.
gh secret delete ANDROID_KEYSTORE_BASE64
gh secret delete ANDROID_KEYSTORE_PASSWORD
gh secret delete ANDROID_KEY_ALIAS
gh secret delete ANDROID_KEY_PASSWORD
gh secret delete RPM_GPG_PRIVATE_KEY_BASE64
gh secret delete RPM_GPG_KEY_ID

# 7. The release App. The App id is read from the repository variable first
#    and from the repository secret second, so either storage works; the key
#    is a secret either way. Both are ALREADY SET as repository secrets
#    (2026-12-19) — the commands are here for a repository that starts over.
gh variable set RELEASE_APP_ID --body "$(cat release-app-id.txt)"
gh secret set RELEASE_APP_ID --body "$(cat release-app-id.txt)"
gh secret set RELEASE_APP_PRIVATE_KEY --body "$(cat release-app-private-key.pem)"

# 8. The tag ruleset: only the release App may create a v* tag.
#    It does not exist yet (2026-12-19: `gh api repos/gazon1/sing/rulesets` is
#    empty), and it is created in the repository settings, against the real
#    installation id of the App from step 7 — see "The tag ruleset".

# 9. Verify the required contexts on dev and main. The title check is a job
#    of the CI gate, so the merge verdict is ONE context and not three: a
#    title that is not a Conventional Commit fails `CI gate`, and the merge
#    is blocked. The contexts are `CI gate` and `easement` — they are
#    already there, and step 9 only reads them back.
gh api repos/gazon1/sing/branches/main/protection \
  --jq '.required_status_checks'
```

Step 8 is what makes "a production tag is never created by hand" a property
of the repository and not a rule somebody remembers: the ruleset refuses a
`v*` tag whose actor is not the release App. Without it, a hand-pushed tag
is a version the pipeline did not allocate, and the publisher would build a
release nobody planned — the one hole in the chain that the workflows
themselves cannot close, because they only ever create the tags they were
authorised to create. **It does not exist yet**, and the production automation
stays off until it does: see **The tag ruleset**.

Step 9 reads a rule back instead of writing one, because the title check does
not need a rule of its own: it is a job of `ci.yml`, and `ci-gate` waits for
it. The merge verdict is one context — `CI gate` — and a pull request whose
title is not a Conventional Commit fails it. A third context would have been a
second way to say the same thing, and the one nobody had put on the branch.

Steps 1 to 6 have to happen **before** the first release cut with the new
workflow: the environment secrets are what the signing jobs read once the
repository copies are gone, and the Android and RPM jobs fail closed when
their key is missing. Step 6 comes after step 5 for a reason: until the
environment secrets are proven to work, the repository secrets are the only
copy of the values that exists — and GitHub will not give them back.

## Turning the automation off

The production automation is switched on by the operator, so it can be
switched off by the operator too. Nothing has to be deleted, and no tag is
moved: a release that was published stays published, and the history stays the
history.

1. **Stop the caller.** The `release` job of `ci.yml` is the only caller that
   publishes — the rehearsal in `semantic-release-dry-run.yml` is a workflow
   of its own and publishes nothing by construction. Remove that job — or make
   its condition false — and merge the change. From that moment no push to
   `main` allocates a version, creates a tag or creates a draft.
2. **Leave the tag ruleset in place.** A ruleset that refuses a hand-made
   `v*` tag is what keeps a person from allocating a version by hand while
   the automation is off. Removing it would open the hole the automation was
   closing.
3. **Empty the environments, if the credentials should not stay reachable.**
   The secrets of `android-signing` and `production` are read only by the
   jobs that name them, and those jobs do not run while the caller is gone —
   but a key that is no longer needed should not be waiting in an environment
   for the day the automation is switched on again. The repository copies of
   the same secrets are reachable by every workflow of the repository, so they
   are the ones to empty first.
4. **Leave the published releases and the package repository alone.**
   `gh-pages` keeps serving the last published repository and the releases
   page keeps the published releases. Switching the automation off does not
   take a release back.

Nothing here introduces a second way of computing a version. The version of a
release is still the tag that semantic-release allocated, and a release cut by
hand is still a version the pipeline did not allocate — which is why step 2
matters.

## The dry runs

| What | How | What it proves | What it does not do |
|---|---|---|---|
| The release policy | `semantic-release-dry-run.yml` → *Run workflow* | the version, the notes and the tag the next release would have — and that the rehearsal wrote nothing: the tags and the releases are read before and after it | push a tag, create a release, write anything — the manual run has no input that could, and the step fails the run if anything changed |
| The packages | `release.yml` → *Run workflow* with a version | that the APK, the `.deb` and the `.rpm` build, install and report the right version | publish a release, publish the DNF repository, touch the draft |

The dry run of the publisher builds everything and keeps it as workflow artifacts;
it never reaches the `publish` job, so it never sees the RPM key and never writes to
`gh-pages`.

## When a release fails halfway

A failure before the final publication leaves the release as a **draft**, and
that is the point of the draft: nothing public was ever promised, and nothing
public has to be taken back.

| Where it failed | What is left behind | What to do |
|---|---|---|
| Before the tag | nothing | push the fix; the next push to `main` runs the pipeline again |
| After the tag, before the artifacts are attached | the tag and the draft | re-run the publisher workflow for that tag; the draft is reused, not recreated |
| After the artifacts, before the staging smoke | the draft with its assets, the staging tree | the staging tree is removed by the cleanup job; re-run the publisher workflow for the same tag |
| After the promotion, before the publication | the draft, the promoted `rpm/` tree | the publisher restores the previous production tree, verifies it and leaves the draft a draft |
| After the publication | a public release | a published release is immutable: a correction is a new release |

Two rules make the retry safe:

- **The draft belongs to semantic-release.** The publisher never creates a
  draft, never deletes one and never recreates one. It completes the draft
  that belongs to the tag it is building, and it refuses to run if a
  *published* release already exists for that tag.
- **A retry replaces only its own assets.** The publisher uploads the assets
  of the same tag with `--clobber` and then checks the whole asset set and
  the checksums again. It never touches an asset of another release, and it
  never removes the draft.

**A production tag is never created by hand.** The tag is the output of the
release decision; a tag pushed by a person is a version the pipeline did not
allocate, and the publisher would build a release nobody planned. If a
release has to be cut by hand, the pipeline is broken — fix the pipeline
instead of working around it.

### The recovery drill

The table above says what the system does on its own. A drill says it, out
loud, on a release that was never meant to be public — because a recovery
procedure that has never been run is a procedure nobody knows.

| Scenario | What the system does by itself | What a person has to do |
|---|---|---|
| The build of one package fails | the job fails, the draft stays a draft, nothing is published | fix the build, re-run the publisher for the same tag |
| An artifact check fails | the check stops the job before the upload; the draft keeps the assets it had | fix what the check found, re-run the publisher for the same tag |
| GitHub could not attach a file | the comparison of the file set fails; the release is not published | re-run the publisher for the same tag — the assets are uploaded again with `--clobber` |
| The publication failed | the draft stays a draft; the production repository is rolled back and verified | re-run the publisher for the same tag |
| The workflow was re-run | the same tag, the same SHA, the same version and the same file set; no second release | nothing |
| The draft survived a failed build | the publisher completes that draft; it never creates a second one and never deletes it | nothing |
| The base of the version is wrong | nothing — the pipeline counts from the tags of the history | fix the record (the snapshot, this document), never the tags |
| The file set of the draft is damaged | the publisher refuses: the set it finds is not the set it built | re-run the publisher for the same tag |

Two rules bound a drill:

- **A drill allocates no version and publishes no version.** The dry runs
  (`semantic-release-dry-run.yml` → *Run workflow*, and `release.yml` →
  *Run workflow*) build and verify without allocating anything: the first
  computes a version and writes it nowhere, the second never reaches the
  `publish` job.
- **A drill is not run on `main` with the production identity.** The
  rehearsals that exercise the publishing path itself — the rollback of the
  production repository, the publication of the draft — are run by the
  operator, with the operator's own credentials and the operator's own risk,
  against a repository whose ruleset refuses the production App's tag.
  This repository has no rehearsal path of its own, and it does not invent
  one: the constraint is recorded in **What is still open**, and the drill of
  #3640 is what has to settle it.

The log of the drill — the tag it ran on, the scenario it exercised and what
the system did — is what closes the requirement. A drill without a log is an
opinion.

## Where the pieces live

| Thing | Where |
|---|---|
| The release policy | `.releaserc.json` |
| The locked toolchain | `package.json`, `package-lock.json`; the Node version is pinned in `mise.toml` |
| The version authority | `.github/workflows/semantic-release.yml` |
| The CI verdict | `.github/workflows/ci.yml` — the `ci-gate` job, check name `CI gate` |
| The publisher | `.github/workflows/release.yml` |
| The title check | `.github/workflows/ci.yml` — the `pr-title` job, inside the `ci-gate` verdict |
| The version facts of a tag | `scripts/release/release-versions.sh` |
| The notes of the release, and the cut of the body | `scripts/release/semantic-release-notes-limit.cjs` |
| The wait for the release draft | `scripts/release/wait-for-release-draft.sh` |
| The policy's own tests | `scripts/tests/test_release_policy.py` |
| The version facts' own tests | `scripts/tests/test_release_versions.py` |
| The specification of the release system | `specs/017-release-pipeline/spec.md` — what the pipeline has to be, not how to run it |
| The register of the specification | `specs/017-release-pipeline/traceability.md` — every requirement, the file that implements it and the test that checks it |
| The decisions | `docs/decisions/2026-12-16-*.md`, `docs/decisions/2026-12-17-*.md`, `docs/decisions/2026-12-18-*.md` |

Who answers what:

| Question | The one that answers it |
|---|---|
| What is the next version? | `semantic-release`, reading `.releaserc.json` |
| What is built, and from which commit? | the release workflow, `release.yml` |
| Is this file good enough to ship? | the checks of the publisher and `scripts/release/` |
| When does the release become public? | the `publish` job of `release.yml`, on the draft semantic-release created |
| Is this change allowed to merge? | the `CI gate` job of `ci.yml` |

One question, one answer. Two components that answer the same question
disagree eventually, and the disagreement is found by a user, not by a gate.

## What is still open

The pipeline in this document is the pipeline in the repository, but the
**automation is not switched on for production yet**, and the reason is
recorded rather than hidden.

**#3640 — the tag baseline audit and the recovery drill — is not finished.**
The version-code baseline *is* established: the codes of every release this
repository has issued were read out of the real `MANIFEST.txt` assets and the
real APKs (`2001`, `2002`, `2003`, `2004`, `2005`, `2006`, `2007`, `2008`; the
highest is `2008`), and the offset `10_000_000` is above all of them.

What the baseline audit has established so far is the *selection*: the tag the
first automatic release counts from is `v0.2.2`, the highest stable tag of the
twelve, and the measurement that shows it is written down in **The bootstrap**.
The *inventory* is established too: `config/docs/releases-snapshot.json`
describes all twelve tags with their state — published, draft, or no release
with the reason why — reconciled against the releases that carry assets, and
the gate refuses a tag the history has and the inventory does not.

What is **not** done is the *rehearsal*: the recovery and rollback drill of a
partially failed release — the drill described in **The recovery drill** and in
`docs/how-to/update-channels.md` — has not been run against this pipeline.
Its log, not its description, is what closes it.

**Until both are done, the production automation stays off.** It is not switched
on by a file in this repository: it is switched on by the operator, and only
after the conditions of this document are met — the tag ruleset in place, the
release App created and installed, the environments carrying their secrets.

The open items, with the requirement each of them answers:

| What is open | Requirement | Issue |
|---|---|---|
| The tag ruleset is not created — it is repository administration, and a rule that names an App that does not exist yet would refuse the pipeline's own tag | FR-030 | #3640 |
| The recovery drill has not been run, so its log does not exist yet | FR-036 | #3640 |
| The issues whose checklist this work answers are still open | — | #3578, #3636, #3637, #3638, #3639, #3648 |

**There is no rehearsal mechanism in this pipeline, and none is invented
here.** A rehearsal on a prerelease tag was the earlier idea, and it does not
work with the pipeline as it stands:

- `.releaserc.json` publishes from `main` only (`branches: ["main"]`), so
  semantic-release allocates no version anywhere else and would push no
  prerelease tag from another branch;
- the manual run of `semantic-release-dry-run.yml` (`workflow_dispatch`) is a dry run:
  it computes the version and the notes and pushes no tag at all;
- `release.yml` starts on a `v*` tag, so a rehearsal needs a tag — and a tag
  pushed by a person is exactly what the tag ruleset exists to refuse.

Choosing a safe rehearsal mechanism is therefore an operator decision, taken
outside this repository with the operator own credentials and the operator own
risk; this document records the constraint it has to satisfy and nothing more:
**a rehearsal may not allocate or publish a version on `main`, and it may not
become a second release authority.** The first release that `main` allocates is
the first release that is public.
