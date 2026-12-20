---
title: "Fedora prereleases use a tilde so an RC can upgrade to its final release"
date: 2026-12-07
status: accepted
deciders: max
tags: ["release", "packaging", "rpm", "deb", "fedora"]
issue: "#3398"
supersedes: "2026-10-16-desktop-package-version-must-satisfy-rpm-and-deb"
---

# Fedora prereleases use a tilde so an RC can upgrade to its final release

> **Partly superseded on 2026-12-16 (#3637).** The `~` ordering rule below
> stands. The owner of the two version strings changed: semantic-release owns
> the version, and `scripts/release/release-versions.sh` derives the MSI base
> and the Linux `~` form from the tag. See
> `docs/decisions/2026-12-16-the-android-version-code-comes-from-the-commit-count.md`.

## Context

The Android APK now carries an explicit, monotonically increasing version code, so
`0.2.2-rc.1`, `0.2.2-rc.2` and `0.2.2` are distinct upgrades. Fedora uses a different
mechanism: DNF compares the package's RPM EVR. A package version is only an update if
`rpm.vercmp(new, installed) > 0`.

The previous desktop decision dropped the dash: `0.2.2-rc.1` shipped as
`0.2.2rc.1`. That string is valid RPM, but RPM orders it **above** the final release:

```
rpm.vercmp("0.2.2rc.1", "0.2.2")     =  1   (prerelease is newer)
rpm.vercmp("0.2.2~rc.1", "0.2.2")    = -1   (prerelease is older)
rpm.vercmp("0.2.2~rc.1", "0.2.2~rc.2") = -1
```

So after installing an RC, `dnf upgrade` did not treat the final release as an
update. This is a release-channel blocker, not cosmetic version spelling.

The old ADR records that `0.2.1~rc.1` had already passed Compose's config-time
validation for both formats, but the decision used the dash-free form anyway. Compose
Multiplatform 1.12.2 also exposes per-format Linux versions, which the old ADR could
not confirm:

```
org.jetbrains.compose.desktop.application.dsl.LinuxPlatformSettings
  setDebPackageVersion(String)
  setRpmPackageVersion(String)
```

## Decision

- The shared `nativeDistributions.packageVersion` stays MSI-safe: it is the numeric
  base, e.g. `0.2.1`.
- The Linux packages use `linux.debPackageVersion` and `linux.rpmPackageVersion`.
  Both receive the tag with `-` replaced by `~`: `0.2.1~rc.1`.
- `scripts/release_version.py` is still the single source of truth. It exposes
  `package_version` (MSI-safe) and `linux_package_version` (EVR-safe). The workflow
  passes both to Gradle; nothing recomputes them in the build.
- The runtime `desktopAppVersion` stays the real tag (`0.2.1-rc.1`), which is what
  `singularity-todo --version` prints and what the update gate compares.
- Debian also treats `~` as "sorts before", so the same Linux version is correct for
  both `.deb` and `.rpm`.

## Rationale

`~` is the native prerelease marker in both RPM and Debian's version comparison. It
expresses the intended ordering directly instead of relying on a spelling that only
happens to be valid. The alternative — a separate numeric release counter for
packages — would duplicate the Android counter and create a second source of truth.

The shared `packageVersion` cannot carry `~` because MSI rejects it
(`Illegal version for 'Msi': '0.2.1~rc.1'`). Per-format Linux properties are the
smallest way to keep MSI working without a second versioning system.

## Consequences

- `v0.2.1-rc.1` ships Linux packages as `0.2.1~rc.1` and the MSI as `0.2.1`; the tag,
  the MSI and the Linux packages legitimately spell the same release differently.
- The release workflow's `verify` step expects the tilde form for `deb` and `rpm`.
- `scripts/release/verify-rpm-prerelease-order.py` builds three real RPMs and runs a
  real DNF upgrade `rc.1 -> rc.2 -> stable` in Fedora 45. A unit test on Python
  strings would not prove DNF's contract.
- A future Compose version that accepts `~` in `packageVersion` could simplify the
  wiring, but the per-format properties remain the explicit place where the Linux
  version lives.

## Links

- Supersedes `docs/decisions/2026-10-16-desktop-package-version-must-satisfy-rpm-and-deb.md`
- Issue #3398
- `.github/workflows/release.yml`
- `desktopApp/build.gradle.kts`
- `scripts/release_version.py`
- `scripts/release/verify-rpm-prerelease-order.py`
- RPM version comparison: https://rpm-software-management.github.io/rpm/manual/dependencies.html
