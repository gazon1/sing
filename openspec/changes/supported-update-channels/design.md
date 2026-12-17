# supported-update-channels - Design

Required: this change crosses Android packaging, desktop packaging, GitHub Pages,
CI secrets and user documentation. It also has a rollback and credential-failure risk.

> **Superseded in part by #3636/#3637 (2026-12-16).** semantic-release now owns
> the version, the tag and the release notes, and the Android version code is
> derived from the commit count instead of a counter file. The paragraphs below
> that name `scripts/release_version.py` or
> `config/release/version-code.txt` describe this change as it was made. The
> decisions that replaced them are
> `docs/decisions/2026-12-16-semantic-release-owns-the-version-tag-and-notes.md`
> and
> `docs/decisions/2026-12-16-the-android-version-code-comes-from-the-commit-count.md`.
>
> **Superseded in part by #3648 (2026-12-17).** The CI verdict has one owner:
> the `ci-gate` job of `ci.yml`. The release workflow became a reusable
> workflow that the CI pipeline calls after the gate, so the release no
> longer polls for a CI run, and the publisher verifies the latest `CI gate`
> check run of the exact SHA through the Checks API instead of filtering a
> list of successful runs. The decision is
> `docs/decisions/2026-12-17-the-ci-gate-is-the-only-verdict.md`.

The architecture rationale is in
`docs/decisions/2026-12-06-supported-update-channels.md`; this document records
only the implementation shape.

## Android

The release job already checks the APK signature against
`ANDROID_CERT_FINGERPRINT`. The missing identity checks are read from
`aapt2 dump badging` by the release workflow itself:

- package name is `com.singularity.todo`;
- version name is the tag without `v`;
- version code is the code the release was given.

The meta job compares that code with every earlier tag merged into origin/main. Prereleases and
stable releases each consume a distinct code; the code must stay within Android's
positive `2_100_000_000` limit. Since #3637 the code is derived from the commit
count rather than read from a counter file.

The RPM repository tree is prepared and verified locally. A draft release is then
created or replaced with its complete asset set. The repository is deployed under a
run-scoped `rpm-staging/<run_id>/` URL, the HTTPS smoke runs against that staging URL,
the tested files are promoted into production `rpm/`, the production URL gets the same
smoke, and only then is the release made public. Obtainium's default stable source then
sees it.

## Fedora repository

`scripts/release/rpm_repository.py` owns the decisions:

1. select exactly one `dist/*.rpm`;
2. sign it with `rpmsign` and verify with `rpmkeys`;
3. copy the signed file into the staging `rpm/x86_64`;
4. run `createrepo_c --database`;
5. sign `repodata/repomd.xml`, export the public key and write the `.repo`
   file;
6. verify metadata, package signatures and the parsed `.repo` policy again.

Linux package versions carry RPM's `~` prerelease marker (`0.2.2~rc.1`), so RPM and
Debian order an RC below its final release. The shared `packageVersion` stays the
numeric MSI base; `linux.debPackageVersion` and `linux.rpmPackageVersion` carry the
tilde form. `scripts/release/release-versions.sh` owns both strings.

Promotion is a byte copy, not a second build: the exact RPM and signed metadata that
passed the staging smoke are copied into `gh-pages/rpm`, and only the unsigned `.repo`
file is rewritten to the production base URL. The production smoke runs the same
`smoke-rpm-repository.sh` against the promoted tree.

The Pages repository is the existing branch, so the release publisher checks it out as a
second checkout and deploys the whole tree. CI and release use the same
`pages-publish` concurrency group with `queue: max`.

The repository is served to users over HTTPS from
`raw.githubusercontent.com/gazon1/sing/gh-pages/rpm`, not from the custom
domain. The integration smoke rejects redirects before DNF runs and covers the
`.repo` file, public key, `repomd.xml`, `repomd.xml.asc` and every metadata file
referenced by `repomd.xml`.

Scriptlet analysis is not part of the helper. The release publishes
`RPM-SCRIPTS.txt` and runs a Fedora 45 container that installs the previous RPM,
seeds owned files under an unprivileged user's `~/.singularity-todo`, upgrades as
root through the HTTPS repository, and checks the files and exact launcher version as
that user.

## Failure and rollback

The publication is fail-closed:

- a tag push without the RPM signing secrets stops in meta;
- an unsigned RPM or metadata file stops the publish job;
- the draft is created only after the local repository tree and asset set pass;
- production `rpm/` changes only after the staging HTTPS smoke passes;
- the release becomes public only after the promoted production repository passes the
  same HTTPS smoke;
- a failed retry replaces a stale draft from the current tag;
- the tag is re-resolved before draft creation and final publication and must still name
  the built `GITHUB_SHA`;
- a published release for the same tag is refused.

If a staging smoke fails, the previous production repository tree is still on
`gh-pages`; the staging tree is left for debugging and the release remains draft. If a
production Pages publication fails after promotion, the release remains draft and a
retry recreates the staging tree and the draft. No second RPM is rebuilt on a retry.

The DNF repository can become visible before the GitHub Release is public; there is no
transaction across the two services. That intermediate state is accepted because the
staging smoke gates production and the published release remains immutable.

The signing key is long-lived. Multi-key verification is not implemented; the rotation
procedure (keep old and new keys, re-sign history or verify both, then retire the old
key) is documented rather than guessed at in code.
