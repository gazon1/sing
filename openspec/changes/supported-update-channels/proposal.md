# supported-update-channels

Issue: #3398. Parent epic: #3400.

## What

Give installed Android and Fedora Desktop copies supported update paths without
adding a custom updater:

- Android: GitHub Releases tracked by Obtainium, with Android's installer
  confirmation.
- Fedora: a signed DNF repository built from the verified release RPM.

## Why

The release workflow already produced signed packages and checksums, but it stopped at
a draft GitHub Release. Obtainium's default GitHub source excludes drafts, so a
sideloaded Android build had no visible update channel. On Fedora the RPM was only a
release attachment; DNF and PackageKit had no repository to query.

## Scope

### In scope

- Publish a stable GitHub Release after Android and Linux artifacts pass verification.
- Verify the Android application id, signing identity and explicit version counter.
- Give every prerelease and stable APK a distinct increasing counter.
- Give Linux prereleases a `~` version so an RC can upgrade to its final release.
- Sign the release RPM and the `createrepo_c` metadata with a dedicated GPG key.
- Publish the signed RPM repository over HTTPS from the existing gh-pages branch.
- Stage the repository under a run-scoped URL and promote only bytes that passed the
  Fedora HTTPS smoke.
- Check `repomd.xml.asc` and every metadata URL, with redirects refused.
- Keep the rpm/ and Allure publications from overwriting each other's Pages tree.
- Prove clean install and upgrade with user-data sentinels in Fedora 45.
- Document user install/update commands, operator secrets and the long-lived
  signing-key rotation procedure.

### Out of scope

- Google Play production publication or promotion automation.
- RuStore publication; that remains the optional #2998/#3001 lane.
- A custom APK installer, desktop updater daemon, or package manager.
- Seeding authenticated user rows for an upgrade test. Backup and migration workstreams
  own row-level data proof.

## References

- `docs/decisions/2026-12-06-supported-update-channels.md`
- `docs/how-to/update-channels.md`
- `.github/workflows/release.yml`
