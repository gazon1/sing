---
title: "The release gate reads a committed snapshot, not GitHub"
date: 2026-10-16
status: accepted
deciders: max
tags: ["release", "ci", "gates"]
---

## Context

`.github/workflows/release.yml` has two jobs that never once agreed with each other,
and nothing checked them:

- `meta` proves a tag sits on `main` with a successful `ci.yml` run for that commit.
  It says nothing about whether a release came out of it.
- `publish` writes `MANIFEST.txt` and `SHA256SUMS.txt`, then attaches whatever is in
  `dist/`. Nothing compared the manifest against the attached files, and nothing
  compared the checksum file against the manifest.

`publish` had never run. Its manifest step computed `files` *inside* a heredoc — so it
wrote the shell source of the command into a data file and left `files=` blank
(#673). The checksums were computed before the manifest existed, so the manifest would
have shipped unsigned. Both defects were invisible precisely because no gate had
anything to say about a release that had never happened.

Two tags, `v0.1.0` and `v0.2.0`, are already tagged and will never have a release.
Their runs died in `meta`, and CI could not install itself at those commits (#635), so
the runs that would have accepted them cannot be reproduced.

## Idea

Ask GitHub, live, on every gate run: "does each `v*` tag have a release, and does that
release's manifest match its assets?"

## Decision

No. `scripts/check-release-tags.py` reads a committed snapshot,
`config/docs/releases-snapshot.json`, refreshed by hand via `--refresh`. It states two
rules:

- **R1** — every tag in the snapshot has a release, *unless* it is listed in
  `tags_without_release` with a reason. v0.1.0 and v0.2.0 are listed, with the exact
  `meta` error each one produced.
- **R2** — each release's `MANIFEST.txt` version and file list, and its
  `SHA256SUMS.txt` coverage, match the assets actually attached, and its `prerelease`
  flag matches the tag.

The check has since gained a second mode, `--dist`, which judges the release being
published from the files that release is made of; it runs in the `publish` job of
`release.yml`, and the reason it lives there rather than in the static lane is in
ADR `docs/decisions/2026-12-04-ci-declares-its-own-checks.md`.

`release.yml` gains a second refusal next to the "tag must be on main" check: if
`gh release view <tag>` already answers, the run stops. A draft counts — a force-moved
tag with a release built from an earlier commit is worse than a failed build, because
the tag and the artifacts disagree and nothing reports it.

## Rationale

A snapshot runs the same way on a developer machine with no token, in `check.sh`, and in
CI — the same arrangement `check-backlog-issue-refs.py` uses, for the same reason. A
gate that needs credentials is a gate nobody runs locally.

R1 without `tags_without_release` would be red by construction: two tags can never
acquire a release, and a gate that can never go green is the same debt as the
always-red advisory gates this repository is retiring (#667). The exceptions are
therefore data, not code, and `--refresh` **preserves them** — GitHub knows that v0.1.0
produced nothing, never *why*, and a refresh that dropped the reasons would convert each
one into a red finding and send the next person hunting for a reason that no longer
exists anywhere.

The gate does not download and re-hash the binaries. That is 380 MB per release, and
the hashes were computed at build time from those same files: recomputing them proves
the upload, not the release. What it checks is the claim each release makes about
itself — the part written by hand.

## Consequences

- A new tag that produces no release is caught by the next run of the check. The
  snapshot is refreshed by hand, and the refresh is what records the tag — so the
  check fails on a snapshot that names a tag with no release and no excuse.
- The check runs where the thing it judges lives. In CI it runs when the snapshot
  itself changed (it is release bookkeeping, not an application invariant, so an
  unrelated pull request does not depend on it); the release being published is
  checked in `release.yml`, against the files the release is made of, in
  `scripts/check-release-tags.py --dist`. Publishing a release therefore no
  longer waits for a manual refresh: the release workflow judges the release it
  is publishing, and the snapshot remains the record of what has been published.
- The rules are covered by data, not by a wiring harness:
  `scripts/tests/test_check_release_tags.py` plants each defect the check exists
  to catch (a manifest that names nothing, a checksum that misses an artifact, a
  tag with no release) and asserts that the check fires. The gate-wiring harness
  that used to hold the positive control (`check-gate-wiring.py`) was removed
  in `b700bf0719`.
- The release-tag refusal in `meta` means re-running an existing tag requires deleting
  the release first. That is the intended cost: the alternative is artifacts that
  disagree with the tag they are named after.

## Links

- `.github/workflows/release.yml` — the `meta` refusals
- `scripts/check-release-tags.py`, `config/docs/releases-snapshot.json`
- `scripts/tests/test_check_release_tags.py` — the rules as data
- `docs/decisions/2026-10-16-desktop-package-version-must-satisfy-rpm-and-deb.md`
