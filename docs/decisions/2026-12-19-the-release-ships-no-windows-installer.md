---
title: 'The release ships no Windows installer'
date: 2026-12-19
status: accepted
tags: ['release', 'ci', 'packaging', 'security']
issue: '#3674'
supersedes: 2026-11-19-a-release-without-a-windows-certificate-still-ships
---

# The release ships no Windows installer

## Context

The release pipeline built four things: the Android APK, the Linux `.deb` and
`.rpm`, and the Windows `.msi`. The Windows half existed in three shapes at
once, and each of them was a separate way for a release to fail:

- `desktop-windows` named the `windows-signing` environment. Naming an
  environment **is** the grant — the certificate would have been readable by
  that job whether or not any of its steps read it;
- the same job read `WINDOWS_CERT_BASE64` and `WINDOWS_CERT_PASSWORD` from a
  step environment and wrote the result into `GITHUB_ENV`, where the Gradle
  build — that is, the repository's own code — could read the production
  password;
- the manual dry run had its own twin job, `desktop-windows-dry-run`, because
  a condition on a signing *step* is not a boundary: a job that names the
  environment already holds the credential.

And all of it was waiting for a credential that does not exist. The
repository has no Authenticode certificate: `WINDOWS_CERT_BASE64` and
`WINDOWS_CERT_PASSWORD` were never provisioned. So the Windows job either
failed closed (no release at all) or was skipped by a guard (a release that
silently has no MSI). Both shapes were already decided by earlier decisions:
`2026-11-19-a-release-without-a-windows-certificate-still-ships` chose
"ship without an MSI", and `2026-12-16-the-release-pipeline-is-scoped-by-environments`
moved the certificate into a `windows-signing` environment that was created
for it and never filled.

The third shape was the cost. The environment, the guard step, the dry-run
twin, the signing step, the verification step, the staging step, the upload,
the `msi` job output, the `publish` condition that read it — all of it existed
to carry a file that the release could not sign and that nobody was asking
for. The RuStore publication that the release was blocking on needs the
Android APK; it does not need an MSI.

## Idea

A platform that cannot be signed is not a platform of the release. Remove the
artifact from the release rather than from the build, and remove the
credential it never had.

## Decision

1. **The release ships no Windows installer.** The `desktop-windows` and
   `desktop-windows-dry-run` jobs are deleted from
   `.github/workflows/release.yml`. `publish` no longer needs them, and its
   condition no longer carries an MSI clause; the artifact set of the release
   is the APK, the `.deb`, the `.rpm` and the repository metadata.
2. **No `windows-signing` environment exists.** The credential it would have
   held is not provisioned, and a job that names an environment holds that
   environment's secrets — so an environment created for a certificate nobody
   has is a grant to nothing that still has to be reasoned about in every
   review of the workflow.
3. **The Windows packaging stays in the build.** `desktopApp/build.gradle.kts`
   still offers the MSI target, and `scripts/release/install-and-smoke-msi.ps1`
   still installs and launches one. What changed is the *release*: it does
   not claim an installer it cannot vouch for. A maintainer can still build
   an MSI locally, and the Gradle task is not a promise about what the
   release contains.
4. **The signability rule is a rule of the system, not a detail of one
   platform.** A platform whose signing credential is absent falls out of the
   release as a whole. It does not appear unsigned, and it does not block the
   release of the platforms that can be signed. This is what
   `2026-11-19-a-release-without-a-windows-certificate-still-ships` decided
   for the MSI — and this decision takes the same rule as the shape of the
   pipeline: the file is absent rather than present and untrustworthy.
5. **The environment boundary is unchanged.** `android-signing` holds the
   Android keystore, `production` holds the RPM key and the DNF repository
   credentials, and no other job names either. Removing the Windows job
   removes one holder of an environment; it does not weaken the rule for the
   holders that remain.

## Rationale

The alternative — keep the job, keep the environment, keep the guard — buys
one thing: the day somebody provisions a certificate, the MSI reappears in the
release with no change to the workflow. The price is paid every day until
then, and the price is not small: two jobs, a credential grant, a secret that
reaches the build through `GITHUB_ENV`, a guard step, an output, and a clause
in the publish condition, all of it reviewed by every change to the workflow
and all of it inert.

The shape that was chosen is the one the repository already had a precedent
for. `v0.2.1` — the release that exists — carries the APK, the `.deb` and the
`.rpm` and no MSI. The manifest and the checksums are computed from the files
that were actually staged, so a release without an MSI is a shape the
pipeline already knows how to describe. Nothing downstream has to be taught
to expect an MSI, because nothing downstream ever did.

The security argument points the same way. The Windows job was the only job
in the pipeline that could leak a production signing password into the
repository's own build scripts, because it was the only one that wrote a
password into `GITHUB_ENV` before running Gradle. Removing the job removes
that path — not by hardening the step that had it, but by deleting the step.
A boundary that has to be maintained is weaker than a boundary that does not
exist, and this one was maintained only in the review of every future change.

What is lost is stated plainly: the release no longer offers a Windows
installer, and there is no path by which one will appear without a new
decision. That is the point — a release that silently grows a platform is a
release whose file set nobody promised.

## Consequences

- `.github/workflows/release.yml` has no `desktop-windows*` job, no
  `windows-signing` environment, and no `WINDOWS_CERT_*` secret. The
  regression test `test_the_release_ships_no_windows_installer` in
  `scripts/tests/test_release_update_channels.py` held that line: the job,
  the environment and the secret must not come back silently. The module was
  removed in PR #3674, so that line is no longer held by a gate.
- `docs/how-to/release.md` and `docs/how-to/update-channels.md` describe a
  release of the APK, the `.deb` and the `.rpm`. The permission matrix and
  the environment table have one row less each.
- The requirement register of the release system (`specs/017-release-pipeline`)
  carries **FR-042**: a release contains no platform artifact that cannot be
  signed. It is the general rule this decision is an instance of.
- `2026-11-19-a-release-without-a-windows-certificate-still-ships` is
  superseded: its "ship without the MSI" rule survives as the general rule,
  and its mechanism — a guard that decides whether to run the MSI job — does
  not, because there is no MSI job to guard.
- `2026-12-16-the-release-pipeline-is-scoped-by-environments` keeps its
  table for the jobs that remain; the `desktop-windows` row of that table and
  the `windows-signing` environment it names are historical.
- The limitation is written down: the release is not installable on Windows
  from its assets. Users on Windows need the Android APK through Obtainium,
  or a locally built installer.

## Links

- Issue #3674
- `docs/decisions/2026-11-19-a-release-without-a-windows-certificate-still-ships`
- `docs/decisions/2026-12-16-the-release-pipeline-is-scoped-by-environments`
- `docs/how-to/release.md`, `docs/how-to/update-channels.md`
- `.github/workflows/release.yml`
- `specs/017-release-pipeline/spec.md` — FR-042
