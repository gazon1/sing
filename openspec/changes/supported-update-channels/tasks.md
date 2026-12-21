# Tasks - supported-update-channels

> **The version-code tasks are superseded by #3637 (2026-12-16).** The counter
> file and the Python module that read it are gone; the version code is derived
> from the commit count by `scripts/release/release-versions.sh`, and its tests
> live in `scripts/tests/test_release_versions.py`. The tasks below are the
> record of how this change was made.

## Phase 1 - release identity

- [x] **scripts/**: verify the APK package name, version name and version code.
  Test: `scripts/tests/test_release_update_channels.py::ReleaseWorkflowTest`.
- [x] **scripts/**: compare the explicit counter with every earlier merged tag.
  Test: `scripts/tests/test_release_update_channels.py::ReleaseWorkflowTest`.
- [x] **config/release/**: keep the next explicit counter.
  Test: `scripts/tests/test_release_versions.py` (superseded: the counter file
  is gone and the code is derived from the commit count).
- [x] **shared/core/config/**: select the Android sideload fallback for the default
  Google Play config when Play Core cannot update the APK, while preserving Play-only
  behavior for a Play-distributed build.
  Test: `shared/src/commonTest/.../UpdateTargetTest.kt`.
- [x] **shared/feature/gate/**: rename the update URL and callback away from `playStore`
  naming so both GitHub Releases and Play are represented honestly.
  Test: `AppVersionGateViewModelTest`.
- [x] **.github/workflows/release.yml**: run both checks on a tagged release before
  publication.
  Test: `scripts/tests/test_release_update_channels.py::ReleaseWorkflowTest`.

## Phase 2 - RPM repository

- [x] **scripts/release/**: sign the release RPM, create and sign repository metadata,
  export the public key and write the DNF repo file.
  Test: `scripts/tests/test_rpm_repository.py`.
- [x] **scripts/release/**: publish the actual RPM scriptlets as `RPM-SCRIPTS.txt`
  instead of claiming a substring search is a security boundary.
  Test: `scripts/tests/test_release_update_channels.py::ReleaseWorkflowTest`.
- [x] **scripts/release/**: add a Fedora 45 clean-install and upgrade smoke that seeds
  owned files under an unprivileged user's `~/.singularity-todo`.
  Test: `scripts/tests/test_verify_rpm_repository.py`.
- [x] **scripts/release/**: use `0.2.2~rc.1` for Linux packages so RPM and DNF order
  an RC below its final release, and prove it with real `rpmbuild`/DNF upgrades.
  Test: `scripts/release/verify-rpm-prerelease-order.py`.
- [x] **scripts/release/**: check `repomd.xml.asc`, every metadata URL named by
  `repomd.xml`, and the fetched `.repo` base URL, all without following redirects.
  Test: `scripts/tests/test_verify_rpm_repository.py`.
- [x] **.github/workflows/release.yml**: remove the run's public staging tree with
  `if: always()`, publish the cleanup under the same Pages concurrency group, and fail
  explicitly when cleanup cannot be completed.
  Test: `scripts/tests/test_release_update_channels.py::ReleaseWorkflowTest`.
- [x] **scripts/release/**: poll the production `repomd.xml` for a bounded interval
  until the promoted metadata is live, then run the unchanged DNF smoke.
  Test: `scripts/tests/test_release_update_channels.py::ReleaseWorkflowTest`.
- [x] **.github/workflows/release.yml**: save the previous production repository,
  restore and republish it if production deploy or smoke fails, then verify the
  rollback over HTTPS before the release can become public.
  Test: `scripts/tests/test_release_update_channels.py::ReleaseWorkflowTest`.
- [x] **.github/workflows/release.yml**: require signing secrets on a tag, sign the exact
  release RPM, deploy a run-scoped staging tree, smoke it, promote the tested bytes into
  production `rpm/`, smoke production and publish the draft only afterwards.
  Test: `scripts/tests/test_release_update_channels.py::ReleaseWorkflowTest`.
- [x] **.github/workflows/ci.yml** + **.github/workflows/release.yml**: serialize the
  Allure and RPM Pages publications under one concurrency group with `queue: max`.
  Test: `scripts/tests/test_release_update_channels.py::PagesConcurrencyTest`.
- [x] **.github/workflows/release.yml**: require a configured Windows job to succeed.
  Test: `scripts/tests/test_release_update_channels.py::ReleaseWorkflowTest`.
- [x] **.github/workflows/release.yml**: replace a stale draft on retry, while refusing
  a published release.
  Test: `scripts/tests/test_release_update_channels.py::ReleaseWorkflowTest`.

## Phase 3 - users and operators

- [x] **docs/**: document Obtainium, DNF install/upgrade commands, signing secrets, the
  explicit counter, HTTPS repository, version-code rule and the COPR rejection.
  Test: `scripts/tests/test_release_update_channels.py::DocumentationTest`.
- [x] **docs/decisions/**: record the distribution and security decision.
  Test: the ADR link and frontmatter are checked by the documentation gate.
- [x] **docs/**: document the long-lived signing key and the rotation procedure; do not
  implement multi-key verification.
  Test: `scripts/tests/test_release_update_channels.py::DocumentationTest`.

## Verification

```bash
python3 -m unittest scripts.tests.test_release_versions
python3 -m unittest scripts.tests.test_rpm_repository
python3 -m unittest scripts.tests.test_verify_rpm_repository
python3 -m unittest scripts.tests.test_release_update_channels
npx --yes @fission-ai/openspec@1.14.0 validate --all --json --strict
```
