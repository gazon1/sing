---
title: 'The release pipeline is scoped by environments and least-privilege permissions'
date: 2026-12-16
status: accepted
tags: ['release', 'ci', 'security', 'tooling']
issue: '#3578'
---

# The release pipeline is scoped by environments and least-privilege permissions

> **The `desktop-windows` row of the table below is historical** (decided on
> 2026-12-19, issue 3674). The Windows job and the `windows-signing` environment are
> deleted: the release ships no Windows installer, because there is no
> Authenticode certificate to sign it with. The rule of this decision — one
> credential per environment, one environment per credential, and the
> environment assignment as the boundary — stands for the jobs that remain.
> See
> `docs/decisions/2026-12-19-the-release-ships-no-windows-installer.md`.

## Context

The release workflow builds signed Android and Linux packages, optionally signs
a Windows MSI, publishes a signed DNF repository and finally publishes a GitHub
Release. All of that ran in one workflow with a single token and no declared
permission boundaries, so every job — including the ones that only compile a
Gradle project and install a package in a throwaway container — could in
principle write a tag, create a release or push to the repository's Pages
branch.

That is a wider blast radius than the work requires. A build job runs the
repository's own build scripts against a tag's contents; it is the part of the
pipeline closest to untrusted input, and it was the part that held the
credentials.

The workflow also read secrets in the wrong place. The `meta` job — the one
that computes the version of a release — read `WINDOWS_CERT_*` and `RPM_GPG_*`
to decide two boolean outputs: is a Windows certificate configured, and is RPM
signing configured. Those answers came out of *repository* secrets, so a
repository secret was readable by a job that had no reason to hold a signing
key, and the secret could not be moved into an environment without breaking
the version computation.

The release policy changes of #3636 and #3638 add two more credentials to the
picture: a GitHub App installation token for the semantic-release tag and draft,
and a narrower separation between 'semantic-release owns the draft' and
'release.yml publishes it'. Those two owners must not share a credential, or
the separation between them is not a boundary at all.

## Decision

**The release pipeline is split by GitHub Environments and explicit
least-privilege permissions.** Every job declares its own `permissions`, the
workflow declares a restrictive default, and the credentials that can sign or
publish live in environments that only the jobs that need them name.

The workflow-level default is `permissions: contents: read`. A job that wants
more has to say so, out loud, in the job.

| Job | Environment | Permissions | Credentials |
|---|---|---|---|
| `meta` | — | `checks: read`, `contents: read` | none |
| `android` | `android-signing` | `contents: read` | Android keystore |
| `desktop` | — | `contents: read` | none |
| `desktop-windows` | `windows-signing` | `contents: read` | Windows certificate, if configured |
| `publish` | `production` | `contents: write` | RPM GPG key, DNF repository write |
| `cleanup-staging` | — | `contents: write` | Pages write |
| `semantic-release` (reusable workflow, called by `ci.yml`) | — | `contents: read` | GitHub App installation token |

One environment holds one credential. The Android job cannot read the Windows
certificate and the Windows job cannot read the Android keystore, because they
name different environments — an environment is a grant, not a label. A single
`production-signing` environment holding both keys would have given both jobs
both keys, and the table would have been a claim rather than a boundary.

The rules behind the table:

- **Build jobs cannot publish.** The Android, desktop and Windows jobs build and
  verify artifacts and upload them as workflow artifacts. They hold no token
  that can create a release, push a tag or write to the Pages branch, so a
  compromised build script cannot publish anything.
- **A signing job cannot sign with another credential.** Each signing credential
  has its own environment and only its own job names it. The keystore cannot be
  read by the job that signs an MSI, and the MSI certificate cannot be read by
  the job that signs an APK.
- **The version computation holds no secret at all.** The `meta` job reads no
  secret, so it needs none: whether a certificate is configured is a property
  of the environment, and the job that holds the certificate is the job that
  looks at it. The Windows job now checks its own certificate and publishes the
  answer as a job output; the publish job reads that output instead of the
  secret.
- **The RPM key fails closed in the job that signs with it.** `publish` has a
  first step that requires `RPM_GPG_PRIVATE_KEY_BASE64` and `RPM_GPG_KEY_ID` in
  the `production` environment and fails the job if either is missing. The
  check moved from `meta` (early, before any build) to `publish` (the job that
  actually signs) — later in the pipeline, but still a hard failure with no
  publication.
- **The publisher is the only job that can publish.** `publish` holds
  `contents: write` and the `production` environment, and it is the only job
  that edits the draft into a public release. The semantic-release workflow
  holds a different credential — an App installation token with contents-write
  and releases scopes — and it never publishes: it creates a draft.
- **Fork PRs get nothing.** The pull-request workflows run with read-only
  permissions and no environment, so an untrusted pull request cannot reach
  the signing keys, the repository credentials or the App token. The PR-title
  check (#3639) is read-only for the same reason.
- **Dry runs are non-publishing.** A `workflow_dispatch` release run builds and
  tests but creates no release, pushes no tag and does not touch the production
  DNF repository. It never reaches the `publish` job, so it never names the
  `production` environment and never sees the RPM key; it does build a signed
  APK and a signed MSI, so it needs the two signing environments. The dry-run
  semantic-release mode uses no write token at all.

The `android-signing` environment holds the Android keystore, the
`windows-signing` environment the Authenticode certificate, and the `production`
environment the RPM signing key and the DNF repository credentials. No
environment protection rule that requires a human approval is configured: this
is a single-maintainer repository, and a required approval would make the
release pipeline unusable rather than safer — the approval would be given by the
same person who pushed the tag. The protection that matters is *which job can see
which secret*, and that is the environment assignment.

The threat boundary the pipeline draws:

```
pull request            -> read-only, no environment, no secret
build job               -> read-only contents, no publishing credential
version computation     -> no secret at all
semantic-release        -> App token: tag + draft release only
android signing         -> android-signing environment: the keystore only
windows signing         -> windows-signing environment: the certificate only
publisher               -> contents: write + production environment: the RPM key
```

The App token is the semantic-release workflow's whole credential, and it is
never given the Android keystore, the Windows certificate or the RPM key. It
cannot sign anything.

The reusable workflow does not change the boundary: it is called by the `CI`
workflow, it holds the same `contents: read` permission, and the App key is
passed to it by the caller as a workflow secret. The caller decides *whether*
to call it — only a push to `main` does — and the called workflow refuses a
publication from any other event.

## Rationale

The threat model here is specific. The build jobs execute the repository's own
Gradle and packaging scripts against the contents of a tag. That is the part of
the pipeline where a mistake becomes code execution, so that is where the
credentials should not be. Everything else in the table follows from the same
sentence: put the credential in the job whose failure would be worst.

Moving the secrets into environments is what makes that separation possible.
As long as the Windows certificate was a repository secret, the version
computation had to read it, and a repository secret is reachable by every job
in every workflow. Once it is an environment secret, only the job that names
the environment can reach it, and the answer to 'is a certificate configured?'
becomes a question the certificate's own job answers.

The one visible cost is that `desktop-windows` now always runs: without a
job-level `if`, the job starts a Windows runner on every release and then skips
the signing steps when no certificate is configured. The alternative — a
certificate check in `meta` — is what put the secret where it did not belong.
An idle runner per release is a cheaper price than a signing key reachable
from a job that computes a version.

The App token is preferred to a personal access token for the same reason the
environments are preferred to repository secrets: a PAT is a credential with
the reach of the person who owns it, and it outlives any single job. An App
installation token is scoped to one repository and to the permissions it was
granted, and it exists to do exactly one thing — push the tag and create the
draft. It is also the only credential that reliably starts the downstream
workflow, because a `GITHUB_TOKEN` tag push does not trigger another
workflow.

Requiring a human approval on the production environment was considered and
rejected. The acceptance criterion was explicitly 'only where they do not
create an unusable solo-maintainer gate', and an approval the same person
who pushed the tag gives is a button, not a control. The environment scoping
is the control that does not need a second human to be meaningful.

## Consequences

- The signing secrets have to be **moved** from repository secrets into the
  `android-signing`, `windows-signing` and `production` environments before the
  next release. Until they are, the Android, Windows and publish jobs fail
  closed with an explicit 'secret … is not set' message. This is a deliberate
  break: the release stops working rather than continuing with the key in the
  wrong place.
- The move cannot be scripted from the old secrets: GitHub never returns the
  value of a secret, so the values have to come from the operator's own store,
  and the old repository secrets may only be deleted once the new environment
  secrets are verified. The certificate fingerprint is a *variable*, not a
  secret, and moves with `gh variable set`.
- The App has to be created and installed on the repository, with its ID in the
  `RELEASE_APP_ID` variable and its private key in the `RELEASE_APP_PRIVATE_KEY`
  secret. Without it the semantic-release workflow fails closed and no tag is
  pushed.
- `desktop-windows` consumes a Windows runner on every release even when no
  certificate is configured.
- The RPM-key failure moved from the `meta` job to the first step of the
  `publish` job. A missing key is still a hard failure with no publication,
  but the pipeline now spends the build time before reporting it.
- The permissions matrix and the threat boundary are documented in
  `docs/how-to/release.md`, so the table above has a second copy that a
  reviewer can check against the workflow.
- Nothing else about the release changed. The APK identity check, the package
  version checks, the RPM signing and repository staging, the rollback path and
  the draft-then-publish order are all still there; only *who can see which
  credential* changed.

## Links

- Issue #3578; parent #3573; epic #3576; tracking #2836
- `.github/workflows/release.yml`, `.github/workflows/semantic-release.yml`,
  `.github/workflows/ci.yml`
- `docs/how-to/release.md`
- `docs/architecture/registering-a-gate.md`
- `docs/decisions/2026-12-16-semantic-release-owns-the-version-tag-and-notes.md`
