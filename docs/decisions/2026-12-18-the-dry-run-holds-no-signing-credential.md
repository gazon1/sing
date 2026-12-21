---
title: 'The dry run holds no signing credential — the boundary is the job environment'
date: 2026-12-18
status: open
tags: ['release', 'ci', 'security']
issue: '#3674'
---

# The dry run holds no signing credential — the boundary is the job environment

> **The Windows half is historical (2026-12-19, #3674).** The
> `desktop-windows` and `desktop-windows-dry-run` jobs are deleted: the
> release ships no Windows installer, because there is no Authenticode
> certificate to sign it with. The rule of this decision — a job that names an
> environment holds its credential, and only the absence of the environment
> creates the isolation — stands for the Android job, which is the one that
> holds a signing key. See
> `docs/decisions/2026-12-19-the-release-ships-no-windows-installer.md`.

## Context

`release.yml` can be started by hand (`workflow_dispatch`) as well as by the tag
push that `semantic-release` creates. The manual path was supposed to be a dry
run: it built the artifacts and published nothing. But it was not isolated from
the production credentials.

The `android` job named the `android-signing` environment unconditionally, and
it provisioned the keystore on every event, including a manual one. The Android
signing passwords were written to `GITHUB_ENV`, so the Gradle build — which runs
the code of the checked-out ref — received the production signing credentials as
environment variables.

The `desktop-windows` job had the same shape: it named `windows-signing` on every
event, so the Authenticode certificate was readable by the job, even though the
signing steps themselves were gated on `github.event_name == 'push'`.

Two facts make that worse than it looks. First, **naming an environment is the
grant**: a job that names `android-signing` holds the production keystore
whatever its steps do, so a condition on a signing step cannot create the
isolation — only the absence of the environment can. Second,
**`workflow_dispatch` can be started for any ref**, and the run then executes the
workflow file and the build scripts of that ref. A manual run is therefore not
trusted code, and pressing the button is not a reason to hand it the production
keys.

## Decision

The signed build and the unsigned build are **two jobs**, and only the signed one
names a signing environment:

- `android` — a tag push only (`if: github.event_name == 'push'`). It names
  `android-signing`, provisions the keystore and signs the APK as before.
- `android-dry-run` — a manual run only (`if: github.event_name != 'push'`). It
  names **no** environment, reads no keystore secret, writes no signing
  password into `GITHUB_ENV`, and builds an **unsigned** APK. What survives of
  the verification is the part that needs no key: the identity of the APK (its
  package, version code and version name) is read from the APK with `aapt2`, and
  the release manifest is checked for the instrumented-test host it must not
  carry. The certificate fingerprint check cannot survive: there is no
  certificate to compare against.
- `desktop-windows` — a tag push only. It names `windows-signing` and signs the
  MSI as before; the step conditions lose their `github.event_name` clauses,
  because the job itself is now the condition.
- `desktop-windows-dry-run` — a manual run only. It names no environment, reads
  no certificate secret, and stages an **unsigned** MSI.
- `publish` stays the only owner of the `production` environment, and it still
  runs for a tag push only.

The dry-run jobs upload their artifacts under names of their own
(`release-android-dry-run`, `release-desktop-windows-x64-msi-dry-run`), so an
unsigned artifact can never answer to a name the publisher collects.

## Rationale

The alternative — one job with a condition on the signing step — does not work,
because the environment is granted at the job level. A job that names
`android-signing` can read the keystore, and the Gradle build it runs can read
the environment variables the job exported. Splitting the job is the only way to
make the absence of the credential structural rather than conditional.

The dry run keeps its value: the packaging, the version calculation and the APK
identity are still exercised on every manual run, so a broken release build is
still caught before a tag is pushed. What is given up is exactly what cannot be
produced without a key — a signature. An unsigned APK is the honest artifact of
a build that had no credential, and it is never published.

## Consequences

- A manual run of `release.yml` starts no job that names an environment at all:
  it cannot reach the keystore, the Authenticode certificate or the RPM key.
- The production APK keeps its signature and keeps failing closed: a missing
  secret in the production job is still an error, not an unsigned release.
- The manual artifacts are unsigned. A dry-run APK must not be uploaded to a
  store: an unsigned APK cannot be installed as an update over a signed one.
- The permissions matrix and the threat boundary in `docs/how-to/release.md`
  were rewritten to match: a manual run may target any ref and is therefore
  untrusted code.

## Links

- `docs/how-to/release.md` — the pipeline, the permissions matrix and the
  environments.
- `docs/decisions/2026-12-16-the-release-pipeline-is-scoped-by-environments.md` —
  the environments and the least-privilege permissions this split refines.
- `docs/decisions/2026-11-19-a-release-without-a-windows-certificate-still-ships.md` —
  why the MSI is optional for a release.
- The test module that read the workflow and proved the boundary was removed in
  PR #3674 — the boundary is no longer checked automatically.
