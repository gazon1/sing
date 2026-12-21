# release-updates

> **The CI-verdict part of REQ-RU-001 is superseded by #3648 (2026-12-17).**
> "Passes CI" now means one thing: the `CI gate` job of the `CI` workflow
> succeeded for that exact commit. The release workflow is a reusable workflow
> called by the CI pipeline after that gate, and the publisher verifies the
> same gate independently through the Checks API. The decision is
> `docs/decisions/2026-12-17-the-ci-gate-is-the-only-verdict.md`.
>
> **The version code part of REQ-RU-002 is superseded by #3637 (2026-12-16).**
> The version code is no longer consumed from an explicit counter file; it is
> derived from the commit count by
> `scripts/release/release-versions.sh`. The scenarios below describe the
> requirement as it was written for this change. The decision that replaced
> them is
> `docs/decisions/2026-12-16-the-android-version-code-comes-from-the-commit-count.md`.

## ADDED Requirements

### Requirement: REQ-RU-001 A stable Android release is visible to the default updater path

A stable Android release **MUST** be published as a non-draft GitHub Release after the
release artifacts and the Fedora repository have passed their checks. The default
Obtainium configuration **MUST** be able to see that release without enabling drafts.

#### Scenario: A stable release becomes visible

- **Given** a tagged commit that passes CI and builds all required artifacts
- **When** the release job verifies the APK, signs the RPM and deploys the repository
- **Then** the GitHub Release becomes non-draft and Obtainium's default GitHub source
  can select its APK

### Requirement: REQ-RU-002 Android updates preserve package identity and increase the version code

Every Android release **MUST** keep the application id `com.singularity.todo` and
the configured signing certificate. Every release, including every prerelease, **MUST**
consume a distinct positive version code from the explicit release counter. The counter
**MUST** be greater than every code used by an earlier tag merged into origin/main and **MUST NOT** exceed
`2_100_000_000`.
The sideload build **MUST** keep its version gate and in-app update offer pointing at a
usable update page. When remote config keeps the default `GOOGLE_PLAY` but Play Core has
no update for an APK it did not install, the sideload build **MUST** fall back to GitHub
Releases rather than suppressing the offer.

#### Scenario: RC1 to RC2 to stable

- **Given** RC1 used version code 2003
- **When** RC2 uses 2004 and the stable release uses 2005
- **Then** each release gate accepts the next code and Android can install each update

#### Scenario: Stable to the next prerelease

- **Given** a stable release used version code 2005
- **When** the next prerelease reuses 2005
- **Then** the release job stops before publishing

#### Scenario: A code exceeds the Android limit

- **Given** `config/release/version-code.txt` contains
  `2_100_000_001`
- **When** the release metadata is parsed
- **Then** the release job stops before building the APK

#### Scenario: An Obtainium APK receives the default Google Play update config

- **Given** an APK installed outside Google Play
- **And** remote config still selects `GOOGLE_PLAY`
- **When** Play Core reports no update
- **Then** the in-app offer opens the GitHub Releases page

#### Scenario: A direct update URL is missing

- **Given** update store type `DIRECT_URL` and a null update URL
- **When** the sideload build selects its update target
- **Then** it opens the GitHub Releases page

### Requirement: REQ-RU-003 Fedora upgrades are served by a signed DNF repository

The project **MUST** publish the verified RPM and its repository metadata to a signed
DNF repository. The published `.repo` file **MUST** require both package
signature and repository metadata signature verification. The repository file, public
key and metadata **MUST** be fetched over HTTPS without following an HTTP redirect.
The smoke **MUST** cover `repomd.xml.asc` and every metadata file referenced by
`repomd.xml`, and **MUST** reject a metadata URL that is not HTTPS.

#### Scenario: DNF installs and upgrades from the repository

- **Given** a user has installed `singularity-todo.repo` over HTTPS
- **When** a newer signed RPM is published
- **Then** `dnf upgrade singularity-todo` installs the newer package and verifies
  the RPM and `repomd.xml` signatures

#### Scenario: A metadata signature redirects

- **Given** the repository's `repomd.xml.asc` answers with a redirect
- **When** the HTTPS smoke fetches the metadata signature
- **Then** the smoke fails before DNF can install anything

#### Scenario: A referenced metadata file redirects

- **Given** `repomd.xml` names a metadata file that answers with a redirect
- **When** the HTTPS smoke fetches that file
- **Then** the smoke fails before DNF can install anything

#### Scenario: A metadata URL is plain HTTP

- **Given** `repomd.xml` names an `http://` metadata URL
- **When** the smoke resolves the metadata URLs
- **Then** the smoke fails before fetching that URL

### Requirement: REQ-RU-004 The repository contains the release artifact

The RPM copied into the DNF repository **MUST** be the same signed bytes attached to the
GitHub Release. The release job **MUST NOT** rebuild or re-sign a second package for the
repository.

#### Scenario: The same RPM has two distribution surfaces

- **Given** a release RPM has been signed and checksummed
- **When** the job publishes it to GitHub Releases and to `gh-pages/rpm`
- **Then** both surfaces refer to the same file bytes

#### Scenario: Promotion copies the tested bytes

- **Given** a staging repository passed the Fedora smoke
- **When** the job promotes it to production
- **Then** the RPM and signed metadata are copied unchanged, and only the unsigned
  `.repo` file is rewritten to the production base URL

### Requirement: REQ-RU-005 Package scripts preserve user data

The release **MUST** publish the RPM's actual scriptlets and prove an in-place upgrade
preserves user data. The test **MUST** install the previous RPM, create owned user data
under an unprivileged test user's `~/.singularity-todo`, upgrade as root through the
HTTPS repository, and verify ownership, permissions, content and the installed
launcher's exact version and versionCode as that user afterwards.

#### Scenario: An upgrade preserves user data

- **Given** the previous RPM is installed and user-owned sentinel and nested files exist
  in the test user's `~/.singularity-todo`
- **When** DNF upgrades to the new RPM
- **Then** the files survive with their ownership and mode intact, and the launcher run
  as that user reports the exact new version and versionCode

#### Scenario: Scriptlets are visible in the release

- **Given** an RPM is about to be published
- **When** the release artifacts are staged
- **Then** `RPM-SCRIPTS.txt` contains the output of
  `rpm -qp --scripts` for that exact RPM

### Requirement: REQ-RU-006 Publication is recoverable without overwriting a release

The workflow **MUST** replace a stale draft with a new draft bound to the current tag,
then verify the complete asset set and checksums. A tag that already has a published
release **MUST** be refused. A pending release publication **MUST NOT** be displaced by
a later advisory Pages publication.

#### Scenario: A retry after a partial release publish

- **Given** a draft release exists for a tag but the previous run stopped before publishing
- **When** the workflow runs again
- **Then** it replaces the draft from the current tag, verifies the assets and publishes it

#### Scenario: A published release is immutable

- **Given** a non-draft release already exists for the tag
- **When** the tag workflow runs
- **Then** the workflow stops before rebuilding or publishing

#### Scenario: The tag moves during the build

- **Given** the workflow built artifacts for `GITHUB_SHA`
- **When** the tag is force-moved before draft creation or final publication
- **Then** the workflow stops rather than attaching old artifacts to the moved tag

### Requirement: REQ-RU-007 Prerelease Linux packages sort below their final release

Linux package versions **MUST** use RPM's `~` prerelease marker
(`0.2.2~rc.1`), so RPM and DNF order RC1 below RC2 below the final release. The shared
MSI `packageVersion` **MUST** remain the numeric `X.Y.Z` base. A real DNF upgrade
**MUST** prove RC1 to RC2 to stable works.

#### Scenario: RC1 upgrades to RC2 and then stable

- **Given** an RPM repository contains `0.2.2~rc.1`, `0.2.2~rc.2` and `0.2.2`
- **When** DNF upgrades from rc.1 to rc.2 and then to the final release
- **Then** both upgrades succeed and the installed version matches each target

#### Scenario: The dash-free form is not shipped

- **Given** a tag `0.2.2-rc.1`
- **When** the Linux package version is derived
- **Then** it is `0.2.2~rc.1`, not `0.2.2rc.1`

### Requirement: REQ-RU-008 Production changes only after the staging smoke

The release workflow **MUST** deploy the prepared repository under a run-scoped staging
URL and run the same Fedora HTTPS install/upgrade smoke against it. Production `rpm/`
**MUST NOT** change until that smoke succeeds. After promotion, the same smoke
**MUST** run against production, and only then may the GitHub Release become public.
Because GitHub Pages rejects files over 100 MB, the signed RPM payload **MAY** live on a
public internal prerelease asset; the signed Pages metadata **MUST** reference that
asset, and the smoke **MUST** perform a real DNF install from the split layout.
Before changing production, the workflow **MUST** save the previous `rpm/` tree. If the
production deploy or smoke fails, it **MUST** restore and republish that tree and prove
the restoration over HTTPS before the GitHub Release can become public. The proof
**MUST** cover the `.repo`, public key, `repomd.xml`, its signature, the checksum of
every metadata file named by `repomd.xml`, and a `dnf makecache` against the restored
repository with `gpgcheck=1` and `repo_gpgcheck=1`.

#### Scenario: Staging smoke fails

- **Given** the staging repository fails the Fedora install/upgrade smoke
- **When** the publish job stops
- **Then** the run's staging tree is removed from `gh-pages`, production `rpm/` still
  serves the previous repository, and the GitHub Release remains a draft

#### Scenario: The production URL is still serving the previous metadata

- **Given** the staging tree passed and its metadata was promoted
- **When** `raw.githubusercontent.com` briefly serves the previous `repomd.xml` with
  HTTP 200
- **Then** the smoke polls for a bounded interval until the expected `repomd.xml` is
  live before running DNF

#### Scenario: The expected metadata never appears

- **Given** the production URL keeps serving metadata that differs from the promoted
  tree
- **When** the bounded polling timeout expires
- **Then** the smoke fails and the GitHub Release remains a draft

#### Scenario: Production smoke fails after promotion

- **Given** the tested repository has been promoted and published to production
- **When** the production HTTPS smoke fails or times out
- **Then** the workflow restores the repository tree saved before promotion, republishes
  it under the same Pages concurrency group, verifies the restored `.repo`,
  public key, `repomd.xml`, signature and all referenced metadata checksums over HTTPS,
  runs `dnf makecache`, and leaves the GitHub Release as a draft

#### Scenario: The rollback cannot be confirmed

- **Given** a production smoke failure triggered a rollback
- **When** the restored repository is not live over HTTPS, or the failed RPM remains
  downloadable
- **Then** the workflow reports a hard cleanup error and does not publish the GitHub
  Release

#### Scenario: A controlled prerelease rehearsal precedes general availability

- **Given** the pull request is green and mergeable
- **When** the project is about to treat the update channel as generally available
- **Then** one controlled prerelease rehearsal proves staging, production, release
  visibility, and a separately induced rollback before the channel is relied on
