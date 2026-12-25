# Supported update channels

Singularity Todo has two supported personal update paths:

- **Android:** GitHub Releases tracked by Obtainium, with Android's normal install
  confirmation.
- **Fedora Desktop:** the project's signed DNF repository.

There is no in-app package manager and no custom updater.

For the personal-use path — which artifact to install, how to update in place
without losing data, and what to do before and after an update — see
[`docs/how-to/backup-recovery-runbook.md`](backup-recovery-runbook.md). What an
in-place upgrade was observed to do with the published artifacts is recorded in
[`docs/how-to/in-place-upgrade-rehearsal.md`](in-place-upgrade-rehearsal.md).

## Android: GitHub Releases + Obtainium

The release workflow publishes a GitHub Release only after the APK, Linux packages,
signed RPM repository and HTTPS clean-install/upgrade smoke have passed their checks.
Stable releases are not drafts.

To install or update:

1. Install Obtainium from its
   [verified release](https://github.com/ImranR98/Obtainium).
2. Add the source `https://github.com/gazon1/sing`.
3. Select the `singularity-<version>-android.apk` asset.
4. Let Android show its package-install confirmation.

Obtainium's default GitHub configuration ignores prereleases and drafts. Stable
releases therefore need no special setting. If you deliberately track a prerelease,
enable **Include prereleases** in Obtainium; drafts remain invisible and are not a
supported update channel.

The Play Core update gate is not the updater for a sideloaded copy. Obtainium checks
for the next release; the app's blocked-version screen links to the same GitHub
releases page.

The two Android mechanisms have separate jobs:

- `AppVersionGate` blocks an unsupported version and always links to the supported
  update page (GitHub Releases for this build).
- `AppUpdateGate` chooses a store from remote config. A sideloaded build with the
  unchanged `GOOGLE_PLAY` default falls back to GitHub Releases when Play Core has no
  update, because Play cannot update an APK it did not install. An explicit
  `DIRECT_URL` with a blank URL also falls back to GitHub Releases. A Play-distributed
  build passes no sideload fallback and keeps the previous Play-only behavior.

The APK keeps the application id `com.singularity.todo`. The release job
checks that id, the signing certificate fingerprint, the version name and the version
code inside the APK, and refuses a counter that is not higher than every earlier merged
tag. Android updates in place, so the app data directory is preserved; do not uninstall
the old build.

Every APK, including every prerelease, gets a version code derived from the
commit it was built from: `10_000_000 + git rev-list --count <sha>`. There is no
counter file to advance. The derivation is monotonic by construction — a later
release commit counts strictly more commits than an earlier one — and every code
the repository has issued before the rule (2001, 2002, 2003, 2004, 2005, 2006,
2007, 2008 — the highest is 2008) is below the offset, so RC1, RC2 and the final
release each get a different, higher code and the first release under the new
rule still installs over the last one under the old one. The release job checks
the derived code against every earlier tag merged into `origin/main` and stops
if one of them owns an equal or higher code.

## Fedora Desktop: signed DNF repository

Install the repository definition once:

```bash
sudo curl --fail --silent --show-error \
  --proto '=https' \
  --proto-redir '=https' \
  --location \
  --max-redirs 0 \
  --output /etc/yum.repos.d/singularity-todo.repo \
  https://raw.githubusercontent.com/gazon1/sing/gh-pages/rpm/singularity-todo.repo
sudo dnf install singularity-todo
```

Later releases are ordinary package updates:

```bash
sudo dnf upgrade singularity-todo
```

PackageKit can perform the same update through the desktop's software-update UI. The
repository file sets `gpgcheck=1` and `repo_gpgcheck=1`; DNF imports
`RPM-GPG-KEY-singularity` from the same repository and refuses an unsigned
package or an unsigned `repomd.xml`.

Linux prereleases use `~`, not a dropped dash: `v0.2.2-rc.1` ships as
`0.2.2~rc.1`. RPM orders that below `0.2.2~rc.2` and `0.2.2`, so `dnf upgrade` moves
an RC installation to the next RC and then to the final release.

The release ships no Windows installer. This repository has no Authenticode
certificate, and an installer that cannot be signed is not an artefact the
release can vouch for. The Windows packaging still exists in the build; the
release simply does not claim it.

The repository and key are served over HTTPS from the gh-pages branch through
raw.githubusercontent.com. The release smoke rejects a redirect, so the first install
cannot silently downgrade to HTTP. The signed package and signed repository metadata
remain the second trust boundary: DNF verifies both before installing anything.

GitHub Pages rejects files larger than 100 MB. The desktop RPM is larger, so its signed
payload lives in the public `internal-rpm-payload` prerelease and the signed Pages
metadata points at that asset. The `.repo`, key, `repomd.xml`, signature and all
metadata remain on Pages. The release smoke performs a real DNF install from that split
layout; the failed payload is removed from the internal release if production smoke
fails.

The repository currently publishes `x86_64` RPMs only. Fedora ARM64 is not a
supported update channel yet.

The desktop app stores its database, attachments, backups and settings under
`~/.singularity-todo`. The release job publishes the actual RPM scriptlets as
`RPM-SCRIPTS.txt` for inspection, then runs a clean Fedora container against the
staging HTTPS repository. It installs the previous RPM, seeds a sentinel and nested
backup file as an unprivileged user, upgrades as root, then verifies the files as that
user and the exact `singularity-todo --version` output. Only after that passes are the
tested RPM and signed metadata promoted to production `rpm/`, and the same smoke runs
again against the production URL.

The smoke fetches the `.repo` file, public key, `repomd.xml`, `repomd.xml.asc` and
every metadata file named by `repomd.xml`. Every request refuses redirects
(`--location --max-redirs 0 --proto '=https' --proto-redir '=https'`), every resolved
metadata URL must be HTTPS, and the fetched `.repo` must point at the URL being
tested.

The run's staging directory is removed and the cleanup is redeployed even when the
staging smoke fails. The cleanup touches only `rpm-staging/<run_id>/` and runs inside
the same Pages concurrency group as release and Allure publication. If the cleanup
cannot be published, the job fails with an explicit error; it never reports a
successful removal it did not perform.

A fallback `cleanup-staging` job also runs after the publication job, including when
that job is cancelled before its cleanup steps. It removes the same run-scoped
directory, verifies that the staging repository URL returns 404/410, and fails with a
diagnostic if the URL is still served.

After promotion, the production smoke waits for `repomd.xml` to match the promoted
metadata before DNF runs. This absorbs the brief `raw.githubusercontent.com` cache
window while still failing on a real timeout or wrong metadata.

Before promotion, the workflow saves the previous production `rpm/` tree. If the
production deploy or smoke fails, that tree is restored and republished, and the
workflow verifies the restored `.repo`, public key, `repomd.xml`, signature, every
metadata file named by `repomd.xml` (including its checksum) and the absence of the
failed RPM over HTTPS. It then runs `dnf makecache` in Fedora 45 against the restored
repository with `gpgcheck=1` and `repo_gpgcheck=1`. A rollback that cannot be confirmed
is a hard failure and the GitHub Release stays a draft.

## Release operator checklist

Provision these secrets in the `production` environment before the next tagged
release:

- `RPM_GPG_PRIVATE_KEY_BASE64`: a base64-encoded dedicated GPG private key.
- `RPM_GPG_KEY_ID`: the key id or fingerprint used for `rpmsign` and
  `gpg --export`.

The key should be dedicated to release signing and must not be used for personal mail
or code signing. The secret is the protection around the private key; keep the key
unlocked for the non-interactive release job.

The Android keystore lives in the `android-signing` environment, and the RPM key
and the DNF repository credentials in `production`. A release job that cannot
see the secret it needs fails closed with an explicit message. See
`docs/how-to/release.md` for the whole matrix.

The publication sequence is:

1. let the `CI gate` of the push to `main` pass, and let semantic-release —
   called by that very CI run — decide the version and push the `v*` tag;
2. build and verify the APK, DEB and RPM;
3. sign the exact RPM that will be attached to the release;
4. write `RPM-SCRIPTS.txt`, `MANIFEST.txt` and
   `SHA256SUMS.txt` from the signed files;
5. prepare and verify the signed repository tree locally;
6. attach the assets to the semantic-release draft and verify its asset set and
   checksums;
7. deploy the tree under `rpm-staging/<run_id>/` on `gh-pages`;
8. run the HTTPS clean-install and upgrade smoke in Fedora 45 against staging;
9. copy the tested RPM and metadata into production `rpm/`, rewrite only the
   unsigned `.repo` file, and verify the promoted tree locally;
10. deploy the promoted `gh-pages` tree and run the same smoke against production;
11. publish the verified release last.

If step 8 fails, production `rpm/` is unchanged and the draft remains a draft.

If a published release exists for the tag, or the derived version code is not
higher than every earlier merged tag, the workflow stops before publishing. The
draft belongs to semantic-release and carries its generated notes: it is never
deleted and never recreated. A retry re-uploads the same asset names with
`--clobber`, and the full asset set and checksums are checked again.

## Post-merge release rehearsal

Before treating the update channel as generally available, perform controlled
rehearsals on dedicated prerelease tags under the parent epic #3400. This is an
operational gate, not a special production failure mode in the workflow. Use a unique
commit for each run; the version code is derived from it, so a rejected rehearsal
never consumes a code that a later one needs.

**The rehearsal tag does not come from the release pipeline.** `.releaserc.json`
publishes from `main` only, and the manual run of `semantic-release-dry-run.yml` is a
dry run that pushes no tag at all, so a prerelease tag has to be produced by the
operator, with the operator's own means. Which means, and in which repository the
rehearsal runs, is an operator decision that this repository does not make. The
constraint the pipeline puts on the drill is that the rehearsal may not
allocate a version on `main` and may not become a second release authority — and
that the rehearsal tag is not a `v*` tag the publisher would treat as a
production release: once the tag ruleset of `docs/how-to/release.md` is in
place, a tag pushed by hand is refused by the repository itself.

Success path:

1. publish the staging repository;
2. pass the Fedora staging smoke;
3. remove the staging directory and confirm every staging URL returns 404/410;
4. promote and publish production;
5. pass the production smoke, including exact `repomd.xml`; and
6. confirm the GitHub Release is public and Obtainium can see its APK.

Rollback rehearsal:

1. keep the previous production tree available;
2. run a second rehearsal tag and induce a controlled failure before the Release is made
   public. At present the workflow has no supported failure switch, so an operator must
   use a controlled repository/branch override or a temporary test-only workflow copy;
   never mutate the production signing secret or production branch for the drill;
3. confirm the previous production `.repo`, key, metadata and signatures are live;
4. confirm the failed rehearsal RPM returns 404/410; and
5. confirm the GitHub Release for the rehearsal tag remains a draft.

Do not add a general-purpose failure switch to the production workflow for this. The
rehearsal is a separate operational run with its own test tag and, if needed, a
temporary controlled environment. Record the Actions run URLs, the observed staging /
production URLs, and the before/after release states in #3400 before the first real
update-channel release. A rehearsal without recorded links is not evidence.

## Repository infrastructure

The current channel stays on the existing GitHub Pages branch because it needs no new
account or credential: `createrepo_c`, `rpmsign`, `rpmkeys` and
`gpg` do the repository work, and the helper only orchestrates them. Cloudsmith
is the preferred hosted alternative to evaluate next, but its free/open-source terms
must be confirmed for FSL-1.1-ALv2 before it can replace this path.

## Signing-key rotation

The RPM signing key is long-lived and dedicated to this repository. Do not rotate it
by swapping the GitHub secret on its own: `rpm_repository.py verify` checks every RPM
in the repository against the current key, so historical packages signed by the old
key would fail verification and the release would stop.

A real rotation is a maintenance procedure, not a secret edit:

1. publish the new public key while keeping the old public key available;
2. decide whether historical RPMs will be re-signed with the new key or remain
   verifiable through the old key;
3. if historical RPMs stay on the old key, change the repository verification to trust
   both keys for the transition (not implemented today) or re-sign the history;
4. verify old and new packages before removing the old public key from the repository;
5. update `.repo` and CI only after all historical packages pass.

Do not implement multi-key management in the release helper until this procedure is
chosen; the current helper deliberately verifies one active key.

## Why not COPR

COPR was evaluated first. Its published FAQ says uploaded material must not be
governed by a license outside Fedora's allowed-license list. This repository includes
the source-available `pro/` area under FSL-1.1-ALv2, and the FSL is not on
that list. The default release artifact excludes `pro/`, but a COPR SCM build
still receives the repository source. The project therefore uses the standard signed
RPM repository path instead.
