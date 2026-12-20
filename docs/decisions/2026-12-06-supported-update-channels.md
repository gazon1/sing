---
title: "Android updates come from GitHub Releases, Fedora updates from a signed DNF repository"
date: 2026-12-06
status: accepted
tags: [release, android, desktop, packaging, security]
issue: "#3398"
---

# Android updates come from GitHub Releases, Fedora updates from a signed DNF repository

> **Two parts superseded on 2026-12-16.** The channels, the Obtainium path and
> the signed DNF repository with its staging and rollback stand. The *version
> code* does not: it is derived from the commit count instead of read from
> `config/release/version-code.txt`, and the *version* itself is owned by
> semantic-release instead of `scripts/release_version.py`. See
> `docs/decisions/2026-12-16-the-android-version-code-comes-from-the-commit-count.md`
> and
> `docs/decisions/2026-12-16-semantic-release-owns-the-version-tag-and-notes.md`.

## Context

The release workflow already builds and verifies a signed Android APK, a Debian
package and an RPM, writes a manifest and SHA-256 checksums, and creates a GitHub
Release. It left the release as a draft, published no DNF repository, and did not
verify that a new APK had a higher Android version code than the release already
installed on a user's phone.

The Android app has Play Core and an update gate, but a Play-distributed install is
not the only supported install. The repository has no Google Play listing credentials
and #2998/#3001 keep RuStore as a separate optional lane. A sideloaded APK therefore
needed a supported update path that does not become a custom installer.

Obtainium's GitHub source excludes draft releases by default. A draft-only pipeline
would build the update and never show it to the updater, even though a person could
download the draft asset manually.

The first version-code proposal derived the number from `X.Y.Z` alone. That
gave `0.2.2-rc.1`, `0.2.2-rc.2` and `0.2.2` the same
`2002`, and Android refuses an update that does not increase the code. The
scheme also allowed zero and values above Android's `2_100_000_000` limit.

The first repository URL was the existing custom domain over HTTP. That is not an
acceptable initial trust channel: a network attacker can replace the `.repo`
file, the public key, the metadata and the package, and the imported key then makes the
attacker's signatures verify. The repository now uses HTTPS from
`raw.githubusercontent.com` instead.

Fedora has a DNF-managed path, but COPR is not an eligible host for this repository as
it stands. COPR's own FAQ forbids material governed by a license that is not on
Fedora's allowed-license list. This repository contains the source-available
`pro/` area under FSL-1.1-ALv2; the default release artifact excludes that area,
but a COPR SCM build still receives the repository source. The Fedora allowed-license
list does not contain the FSL. The remaining standard path is a signed RPM repository
served over HTTPS from the project's existing gh-pages branch.

## Decision

### Android

The supported personal sideload channel is **GitHub Releases tracked by Obtainium**.
There is no custom installer and no background APK update daemon. The Android system
installer still asks the user to confirm the package replacement.

The release is created as a draft after its artifacts and local signed repository tree
have passed. It becomes public only after the staging HTTPS smoke passes, the tested
repository is promoted to production, and the production HTTPS smoke passes.
Obtainium's default stable-release setting then sees it without special draft handling.

The same release keeps:

- the application id `com.singularity.todo`;
- the signing identity whose SHA-256 fingerprint is stored in the repository variable
  `ANDROID_CERT_FINGERPRINT`;
- an explicit positive version code from `config/release/version-code.txt`, consumed
  once per published APK.

The sideload channel also resolves the interaction between the two Android update
mechanisms. `AppVersionGate` blocks an unsupported version and links to GitHub Releases.
`AppUpdateGate` still selects a store from remote config, but a sideloaded build whose
default `GOOGLE_PLAY` check finds no update falls back to GitHub Releases instead of
silently suppressing the offer. An explicit direct URL is respected; a missing direct
URL falls back to the releases page. A Play-distributed build passes no sideload fallback
and keeps the Play-only behaviour. The global `UpdateStoreType` default is unchanged.

The release workflow verifies the package name, version name, version code and
certificate from the APK itself. On a tag push it also refuses a code that is not
greater than every earlier tag merged into origin/main, including prereleases.

### Fedora Desktop

The supported channel is a **signed DNF repository** served from the gh-pages branch:

```
https://raw.githubusercontent.com/gazon1/sing/gh-pages/rpm/singularity-todo.repo
```

The RPM attached to the GitHub Release is the canonical artifact. `release.yml`
installs the release build tools, signs that exact file, recomputes the manifest and
checksums from the signed file, and copies the same bytes into the repository. There is
no second rebuild.

Linux package versions use RPM's `~` prerelease marker: `v0.2.2-rc.1` ships as
`0.2.2~rc.1`, which sorts below `0.2.2~rc.2` and `0.2.2`. Without it, RPM orders
`0.2.2rc.1` above `0.2.2` and `dnf upgrade` would not move an RC user to the final
release. The shared `packageVersion` stays the numeric base for MSI; the per-format
Linux properties carry the tilde form. See
`docs/decisions/2026-12-07-fedora-prerelease-version-order.md`.

`createrepo_c` writes the repository metadata. The RPM and
`repodata/repomd.xml` are both signed with a dedicated GPG key. The published
`.repo` file requires `gpgcheck=1` and `repo_gpgcheck=1`, so DNF
verifies both the package and the repository metadata. The helper does not claim to
analyze arbitrary shell scriptlets. The actual `rpm -qp --scripts` output ships as
`RPM-SCRIPTS.txt`, and a Fedora 45 container installs the previous RPM over
HTTPS, seeds a sentinel under `~/.singularity-todo`, upgrades, and checks that the
sentinel and the installed launcher survive.

The repository is published in two phases. The prepared tree is first deployed under
`rpm-staging/<run_id>/`; the same Fedora smoke runs against that staging HTTPS URL.
Only after it passes are the tested RPM and signed metadata copied byte-for-byte into
`rpm/`, the unsigned `.repo` file is rewritten to the production base URL, and the
same smoke runs again against production. If the staging smoke fails, the old
production `rpm/` tree remains in place and the new package is not visible to DNF. A
cleanup step with `if: always()` removes the run's public staging tree and redeploys
`gh-pages` under the same `pages-publish` group; a failed cleanup is an explicit job
failure, not a claimed removal.

The production smoke waits for its `repomd.xml` to match the promoted metadata before
running DNF. This is a bounded poll, not an unbounded retry: a CDN still serving the
previous 200 response is delayed, while a genuinely wrong or absent metadata file
still fails the release.

Before promotion, the previous production `rpm/` tree is copied to a run-scoped backup.
If the production deploy or smoke fails, that exact tree is restored, republished under
the same `pages-publish` group, and verified over HTTPS. Verification covers the
`.repo`, public key, `repomd.xml`, its signature, every metadata file named by
`repomd.xml` (including its checksum), and `dnf makecache` with both GPG checks. The
failed RPM must also be absent from the public RPM URL. A rollback that cannot be
confirmed is a hard failure; the GitHub Release stays a draft.

After merge, the channel still needs one controlled prerelease rehearsal for both the
success path and the rollback path. CI's YAML tests and the Fedora repository tests do
not prove GitHub Pages/CDN behavior across sequential deployments. The rehearsal is an
operational gate recorded in epic #3400, not a permanent failure switch in the workflow.
It uses dedicated tags and unique counters, and records the Actions run URLs and
observed release states; a rehearsal without those links is not evidence.

## Rationale

GitHub Releases plus Obtainium is the smallest supported sideload path. It uses an
established updater, keeps Android's install confirmation, and needs no new app code.
Publishing instead of leaving a draft is what makes the default Obtainium configuration
work; asking every user to enable drafts would make a draft-only release look like a
repository bug.

A signed repository is the smallest Fedora path that PackageKit and DNF already know.
It reuses the existing RPM rather than introducing a desktop updater. COPR was checked
first and rejected on its published license policy, not on convenience.

Staging the repository before promotion costs one extra Pages deploy and one extra
container run. It buys a real invariant: an RPM or scriptlet that fails the install or
upgrade smoke never reaches the production DNF channel. Regenerating metadata after
the smoke would break the "same bytes" property, so promotion copies the tested tree
and rewrites only the unsigned `.repo` file.

## Consequences

- A tag release now fails closed until `RPM_GPG_PRIVATE_KEY_BASE64` and
  `RPM_GPG_KEY_ID` are provisioned. A dry run still packages without them.
- The Pages branch is shared by the Allure publication. Both publishers use the same
  `pages-publish` concurrency group with `queue: max`, so a pending
  release cannot be displaced by a later Allure run.
- Windows is optional only when no signing certificate is configured. When
  `windows_cert=true`, a failed Windows build, signature or smoke test blocks the
  release.
- A retry deletes a stale draft and recreates it from the current tag. A published
  release for the same tag remains immutable; the workflow refuses to overwrite it. The
  downloaded draft asset set and checksums are verified before the repository becomes
  public.
- The tag is resolved again before creating the draft and before the final publication;
  it must still equal the built `GITHUB_SHA`, so a force-moved tag cannot label old
  binaries as a new commit.
- Users who install the RPM from the repository receive later versions through
  `dnf upgrade` or PackageKit. The GitHub Release remains the source of the
  canonical package and checksums.
- The repository is served over HTTPS from `raw.githubusercontent.com`. The
  initial `.repo` file, public key and metadata are authenticated by TLS, and
  the signed RPM and signed `repomd.xml` are checked again by DNF.
- Production `rpm/` changes only after the staging HTTPS install/upgrade smoke passes.
  A failed smoke leaves the previous production repository serving DNF users. There is
  still no transaction across Pages and GitHub Releases: the repository can be visible
  while the GitHub Release is a draft, and the safe retry and immutable published
  release remain the recovery contract.
- A failed or cancelled staging run removes its own `rpm-staging/<run_id>/` directory
  before the job ends. The cleanup deploys within the same Pages concurrency group, so
  it cannot overwrite Allure or another release's publication, and it touches only the
  current run's directory. A separate fallback job runs `if: always()` after `publish`
  to cover cancellation; it waits for the staging URL to return 404/410 and fails with
  a diagnostic if the URL is still served.
- A failed production deploy or smoke restores the production `rpm/` tree saved before
  promotion and checks the restored `.repo`, public key, `repomd.xml`, signature, all
  referenced metadata checksums, `dnf makecache` and failed-RPM absence. A failed
  restoration is reported explicitly and still leaves the GitHub Release as a draft.
- The HTTPS smoke checks the `.repo` file, the public key, `repomd.xml`,
  `repomd.xml.asc` and every metadata file named by `repomd.xml`. Each fetch uses
  `--location --max-redirs 0 --proto '=https' --proto-redir '=https'`, and each
  resolved metadata URL must be HTTPS. It also parses the fetched `.repo` file and
  refuses a base URL that does not match the repository being tested.
- The signing key is treated as long-lived. Replacing the secret alone is not a
  rotation: the helper verifies every RPM against the current key, so an old package
  signed by a retired key would fail. Rotation procedure is documented in
  `docs/how-to/update-channels.md`; multiple simultaneously trusted keys are not
  implemented.
- Every prerelease and stable APK consumes a distinct counter. A new tag cannot reuse
  or lower a code used by an earlier merged tag.
- On 2026-12-06 an emulator installed `v0.2.1` and then `v0.2.2` with
  `adb install -r`. Those two legacy APKs used the old arithmetic; the reported
  versionCode changed from 2001 to 2002, the
  first-install time and data directory stayed the same, and both APKs carried the same
  signing certificate. That proves the package-manager replacement path; authenticated
  row-level data remains covered by the backup and migration workstreams.
- On 2026-12-06 a Fedora 45 container fetched a temporary repository over HTTPS,
  installed a signed previous RPM, and created a sentinel plus nested backup file as
  the unprivileged `singtest` user. DNF upgraded as root with
  `gpgcheck=1` and `repo_gpgcheck=1`; the test then verified ownership, mode 0600,
  read and content as `singtest`, and ran the launcher as that user with the exact
  version and versionCode. This proves the HTTPS initial fetch, DNF upgrade, user-data
  preservation and both signature checks.
- On 2026-12-07 the real jpackage builds produced `VERSION=0.2.1~rc.1` for the RPM and
  `Version: 0.2.1~rc.1` for the DEB. Fedora 45's own `rpm.vercmp` reported
  `0.2.2rc.1 > 0.2.2` and `0.2.2~rc.1 < 0.2.2`. A Fedora 45 container then built
  `0.2.2~rc.1`, `0.2.2~rc.2` and `0.2.2` and upgraded through all three with DNF.
- COPR can be revisited only if the repository's source offered to COPR is eligible
  under Fedora's allowed-license policy.
- Cloudsmith is the next hosted repository candidate to evaluate, but it needs an
  account and written confirmation that the FSL-1.1-ALv2 source area qualifies for its
  open-source terms; this change keeps the no-new-account path.

## Links

- Issue #3398 and parent #3400
- `.github/workflows/release.yml`
- `config/release/version-code.txt`
- `scripts/release/rpm_repository.py`
- `scripts/release/verify-rpm-repository.py`
- `scripts/release_version.py`
- `docs/how-to/update-channels.md`
- COPR FAQ: https://docs.copr.fedorainfracloud.org/user_documentation.html
- Fedora allowed licenses: https://docs.fedoraproject.org/en-US/legal/allowed-licenses/
- Obtainium GitHub source: https://github.com/ImranR98/Obtainium
