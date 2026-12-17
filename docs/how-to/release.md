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
  release.yml ── meta ── android ── desktop (deb, rpm) ── desktop-windows
        │
        ▼
  publish: attach the artifacts to THAT draft → sign and stage the DNF
        repository → smoke it over HTTPS → publish the draft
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

## The commit convention

The repository merges pull requests with a **squash**, so the pull request title
becomes the commit subject on `main` — and the commit subject is what the release
notes and the version bump are computed from. The title is therefore part of the
release contract, and the `PR title` workflow checks it before the merge.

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

The scope is optional and free-form. A breaking change is either a `!` after the
type/scope, a `BREAKING CHANGE:` footer, or both.

The check runs with read-only permissions and no secrets, so it also runs for pull
requests from forks. It changes nothing: no commit, no label, no tag, no version
file.

## The release policy

The policy lives in `.releaserc.json`, and only there:

| Setting | Value | Why |
|---|---|---|
| `branches` | `["main"]` | Only `main` publishes. A feature branch, a hotfix branch, a pull request and a manual run never allocate a version. |
| `tagFormat` | `v${version}` | The tag of a release is `v` + the SemVer version. |
| `commit-analyzer` | `angular` preset plus the rules above | One grammar, one rule set — the same one the PR title check uses. |
| `release-notes-generator` | default | The notes are the GitHub Release body. |
| `@semantic-release/github` | `draftRelease: true` | The draft is created with the notes and published by the publisher, after the artifacts are verified. |
| comments and labels | off | The release job needs no pull-request write permission. |
| `@semantic-release/changelog`, `@semantic-release/git` | **not used** | The GitHub Release is the changelog. There is no generated file and no commit that writes one. |

**The previous release** is the highest **stable** tag. A release candidate
(`v0.2.3-rc.7`) is not a stable release: it does not move the version forward, so
the release that follows a candidate series is the stable `0.2.3`, not `0.2.4`.

**The first release** of a history with no tag at all is `1.0.0` — a repository that
has never released does not start at `0.0.1`. In this repository the first tag
already exists, so the rule is only the documented fallback.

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
pushed, so that the window between the last check and the tag is as small as it
can be.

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
pipeline publishes one version per release, and the formats it writes (MSI, Deb,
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
releases can therefore never claim the same code, and a retry cannot change it.

The publisher proves this before it builds anything: every earlier tag on `main`
must own a **lower** code than the new one, or the release stops.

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
| `semantic-release.yml` | `release` | `contents: read` | — | none (the App token is minted in the step that needs it) | read the history, push the tag, create the draft |
| `release.yml` | `meta` | `checks: read`, `contents: read` | — | **none** | read the tag, compute the version facts, check that the tag is on `main` and that the `CI gate` of this SHA is green |
| `release.yml` | `android` | `contents: read` | `android-signing` | `ANDROID_KEYSTORE_*`, `GOOGLE_CLIENT_ID` | build and verify the APK, sign it |
| `release.yml` | `desktop` | `contents: read` | — | none | build, install and smoke-test the `.deb` and the `.rpm` |
| `release.yml` | `desktop-windows` | `contents: read` | `windows-signing` | `WINDOWS_CERT_*` | build the MSI and sign it (the MSI is optional: without a certificate there is none) |
| `release.yml` | `publish` | `contents: write` | `production` | `RPM_GPG_*` | attach the artifacts, publish the draft, sign and publish the DNF repository |
| `release.yml` | `cleanup-staging` | `contents: write` | — | none | remove this run's staging tree from `gh-pages` if the publish failed |
| `pr-title.yml` | `conventional-commit` | `contents: read` | — | none | read the pull request title from the event payload and lint it |
| `ci.yml` | every job | declared per job | — | none (except where stated) | the ordinary gates |

Three things follow from the table:

- **A build job cannot publish.** `android` and `desktop` have `contents: read`
and no release environment. They cannot create a release, push a tag, attest an
  artifact or touch the package repository.
- **A signing job cannot sign with another credential.** `android` names
  `android-signing` and `desktop-windows` names `windows-signing`, so neither
  job can read the other's key. `publish` names `production`, so no build job
  can reach the RPM key, and the RPM key cannot be used to sign an APK.
- **A dry run gets no production credential.** The dry-run path of `release.yml`
  never reaches the `publish` job (it is gated on `github.event_name == 'push'`),
  so it never names the `production` environment and never sees the RPM key. It
  does reach the two signing environments — it builds a signed APK and a signed
  MSI, and it fails closed when a key is missing. The dry run of
  `semantic-release.yml` runs `--dry-run --no-ci` with the read-only
  `GITHUB_TOKEN`, and it is the only mode a manual run can reach: the manual
  dispatch has no input that turns it into a publication, so it never holds
  the App token at all.
- **The release waits for the gate instead of asking for a verdict.** The
  `release` job of `ci.yml` holds `contents: read` and nothing else, and it
  starts the reusable workflow only after `ci-gate` succeeded. The release
  workflow therefore cannot read a CI verdict of its own — it does not need
  `actions: read`, and it does not have it.

## The threat boundary

The pipeline runs code from the repository. The boundary is therefore:

1. **Untrusted code** — a pull request, especially from a fork. It runs in the
   `CI` workflow, which holds no production secret and no write token. The
   `PR title` workflow is the same: read-only, no secrets, so it runs for forks.
2. **Trusted code** — `main`, after review and after CI. The release workflows
   only ever run code from a tag on `main`, or from the commit of a push to
   `main` (the reusable workflow runs the file of that very commit). A pull
   request cannot start them: the tag trigger needs a tag, the release job
   needs a push to `main`, and `workflow_dispatch` always runs the workflow
   file of the default branch.
3. **The signing steps** — each one holds exactly one credential, in its own
   environment: the Android keystore in `android-signing`, the Authenticode
   certificate in `windows-signing`. Neither job can reach the other's key.
4. **The publish step** — the one place where a credential can change something
   outside the repository. It is a separate job, in its own environment, with
   `contents: write`, and it runs last. It holds the RPM key and nothing else.

The GitHub App that pushes the tag is a fifth, narrower identity: it can write
contents and releases, and nothing else. It has no signing key, no package
repository credential and no access to the environments.

## The environments

| Environment | Secrets | Jobs that name it |
|---|---|---|
| `android-signing` | `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD` | `android` |
| `windows-signing` | `WINDOWS_CERT_BASE64`, `WINDOWS_CERT_PASSWORD` | `desktop-windows` |
| `production` | `RPM_GPG_PRIVATE_KEY_BASE64`, `RPM_GPG_KEY_ID` | `publish` |

`ANDROID_CERT_FINGERPRINT` is a **variable**, not a secret: it is the fingerprint
of the signing certificate, not the certificate. It lives in the
`android-signing` environment as an environment variable and reaches the
`android` job through the `vars` context. An environment variable of that name
shadows a repository variable of the same name, so the migration does not have
to be atomic: until the environment variable exists, the repository variable is
still read.

The secrets are **environment** secrets, not repository secrets: a job that does
not name the environment cannot read them, whatever it runs. One environment per
credential is the point of the split: the Android job cannot read the Windows
certificate, and the Windows job cannot read the Android keystore, because they
do not name the same environment. An environment is a grant, not a label — a
shared signing environment holding both keys would have given both jobs both
keys, and the table above would have been a claim rather than a boundary.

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
| `RELEASE_APP_ID` | repository variable | the App's id |
| `RELEASE_APP_PRIVATE_KEY` | repository secret | the App's private key (PEM) |

The App needs **contents: write** (to push the tag) and **pull requests: write**
only if the success/failure comments are enabled — they are not, so it does not
need it. It must not be given the Android, Windows or RPM credentials: those
belong to the environments, which the App never names.

The private key reaches the release workflow as a **workflow secret of the
caller**: the `release` job of `ci.yml` passes `RELEASE_APP_PRIVATE_KEY`
explicitly to the reusable workflow, and no other secret is passed. A
reusable workflow cannot read the caller's secrets on its own, so the
passing is an explicit grant — the caller decides which credential the
called workflow holds.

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
# 1. The three environments.
gh api --method PUT repos/gazon1/sing/environments/android-signing
gh api --method PUT repos/gazon1/sing/environments/windows-signing
gh api --method PUT repos/gazon1/sing/environments/production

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
gh secret set WINDOWS_CERT_BASE64 --env windows-signing \
  --body "$(cat authenticode.pfx.b64)"
gh secret set WINDOWS_CERT_PASSWORD --env windows-signing \
  --body "$(cat authenticode-password.txt)"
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
gh secret list --env windows-signing
gh secret list --env production
gh variable list --env android-signing

# 5. Verify the jobs: a dry run of release.yml builds the signed APK and the
#    signed MSI, and fails closed with 'secret … is not set' when a key is
#    missing from the environment it belongs to.

# 6. ONLY NOW: delete the old repository secrets.
gh secret delete ANDROID_KEYSTORE_BASE64
gh secret delete ANDROID_KEYSTORE_PASSWORD
gh secret delete ANDROID_KEY_ALIAS
gh secret delete ANDROID_KEY_PASSWORD
gh secret delete WINDOWS_CERT_BASE64
gh secret delete WINDOWS_CERT_PASSWORD
gh secret delete RPM_GPG_PRIVATE_KEY_BASE64
gh secret delete RPM_GPG_KEY_ID

# 7. The release App.
gh variable set RELEASE_APP_ID --body "$(cat release-app-id.txt)"
gh secret set RELEASE_APP_PRIVATE_KEY --body "$(cat release-app-private-key.pem)"

# 8. The tag ruleset: only the release App may create a v* tag.
#    (the ruleset itself is created in the repository settings)

# 9. The PR title check as a required status check on dev and main.
gh api repos/gazon1/sing/branches/main/protection \
  -X PUT -F required_status_checks='{"contexts":["CI gate","easement","Conventional Commit title"]}'
```

Step 8 is what makes "a production tag is never created by hand" a property
of the repository and not a rule somebody remembers: the ruleset refuses a
`v*` tag whose actor is not the release App. Without it, a hand-pushed tag
is a version the pipeline did not allocate, and the publisher would build a
release nobody planned — the one hole in the chain that the workflows
themselves cannot close, because they only ever create the tags they were
authorised to create.

Steps 1 to 6 have to happen **before** the first release cut with the new
workflow: a secret that is still a repository secret is invisible to a job that
names an environment, and the Android, Windows and RPM jobs fail closed when
their key is missing. Step 6 comes after step 5 for a reason: until the
environment secrets are proven to work, the repository secrets are the only
copy of the values that exists.

## The dry runs

| What | How | What it proves | What it does not do |
|---|---|---|---|
| The release policy | `semantic-release.yml` → *Run workflow* (dry run) | the version, the notes and the tag the next release would have | push a tag, create a release, write anything — the manual run has no input that could |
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

## Where the pieces live

| Thing | Where |
|---|---|
| The release policy | `.releaserc.json` |
| The locked toolchain | `package.json`, `package-lock.json`; the Node version is pinned in `mise.toml` |
| The version authority | `.github/workflows/semantic-release.yml` |
| The CI verdict | `.github/workflows/ci.yml` — the `ci-gate` job, check name `CI gate` |
| The publisher | `.github/workflows/release.yml` |
| The title check | `.github/workflows/pr-title.yml` |
| The version facts of a tag | `scripts/release/release-versions.sh` |
| The policy's own tests | `scripts/tests/test_release_policy.py` |
| The version workflow's own tests | `scripts/tests/test_semantic_release_workflow.py` |
| The title check's own tests | `scripts/tests/test_pr_title_workflow.py` |
| The version facts' own tests | `scripts/tests/test_release_versions.py` |
| The publisher's own tests | `scripts/tests/test_release_update_channels.py` |
| The decisions | `docs/decisions/2026-12-16-*.md` |

## What is still open

The pipeline in this document is the pipeline in the repository, but the
**automation is not switched on for production yet**, and the reason is
recorded rather than hidden.

**#3640 — the tag baseline audit and the recovery drill — is not finished.**
The version-code baseline *is* established: the codes of every release this
repository has issued were read out of the real `MANIFEST.txt` assets and the
real APKs (`2001`, `2002`, `2003`, `2004`, `2005`, `2006`, `2007`, `2008`; the
highest is `2008`), and the offset `10_000_000` is above all of them. What
is *not* established is the tag baseline semantic-release will start from:
the existing `v*` tags were created by hand, one per release attempt, and
the set of them that semantic-release will treat as "the previous release"
has to be audited against the history before the first automated release.
The recovery and rollback drill of a partially failed release — the
rehearsal described in `docs/how-to/update-channels.md` — has not been run
against this pipeline either.

Until both are done, the first production release is a rehearsal: cut it on a
prerelease tag, watch the whole chain, and only then let `main` allocate a
stable version.
