---
title: 'The Android version code is the commit count plus a fixed offset'
date: 2026-12-16
status: accepted
tags: ['release', 'android', 'packaging', 'tooling']
issue: '#3637'
---

# The Android version code is the commit count plus a fixed offset

This decision supersedes the Android-counter part of
`2026-12-06-supported-update-channels`. The rest of that decision still stands.

## Context

Android updates are only installable over an installed app when the new
`versionCode` is strictly higher. The repository therefore needed one number
per release, and it kept that number in `config/release/version-code.txt` — a
committed file that a human had to advance by hand before every release.

That file was the only piece of the release pipeline that no tool derived from
anything. Everything else about a release could be computed from the tag; the
counter could not, because the counter was not derivable from the tag at all.
The consequence was a release step that was not checkable: a forgotten bump
produced an APK that could not be installed over the previous one, and a
careless bump produced a code that skipped a release. Both failures were found
by a person, late.

The counter also had a second source of truth problem. `config/docs/releases-snapshot.json`
describes the published releases, but it only goes through `v0.2.2` and carries
the older arithmetic (`major*1_000_000 + minor*1_000 + patch`). The file in the
tree said `2008` while the snapshot's last entry said `2002`, so neither could
be used as the baseline without auditing the actual published releases.

The audit of the real releases read the code out of the `MANIFEST.txt` each
release carries and out of the APK itself, and found: `v0.2.1-rc.1` (`2001`),
`v0.2.1` (`2001`), `v0.2.2` (`2002`), `v0.2.3-rc.1` (`2003`), `v0.2.3-rc.3`
(`2004`), `v0.2.3-rc.4` (`2005`), `v0.2.3-rc.5` (`2006`), `v0.2.3-rc.6`
(`2007`) and `v0.2.3-rc.7` (`2008`). The two published releases are `v0.2.2`
(`2002`) and `v0.2.3-rc.7` (`2008`); the rest are drafts that carry a code
but were never published. The highest code ever issued is therefore `2008`,
and every code is below `1_000_000` — the old scheme could not reach the
10,000 boundary while the project is on `0.x`.

Meanwhile the version itself stopped being a number that could be encoded in a
code at all. semantic-release owns the version, and it derives it from the
commits, so the version of the next release is not known before the release
commits are merged. A `versionCode` derived from the version would then have to
be computed at build time from a version that does not exist yet — which is a
circular dependency, and the reason the counter cannot be derived from the
version any more.

## Decision

**The Android `versionCode` of a release is `10_000_000` plus the number of
commits reachable from the release's commit.**

```
version_code = 10_000_000 + git rev-list --count <sha>
```

The offset is calibrated, not chosen for looks: every version code this
repository has actually issued (`2001` … `2008`) is below `10_000_000`, so
every code produced by this rule is strictly above every code ever issued.
An update therefore always installs over the APK a user already has, including
over the `v0.2.3-rc.7` prerelease.

The commit count is what makes the code monotonic without a file to advance:

- a commit's reachable set contains all of its ancestors' commits, so a later
  release commit counts strictly more than an earlier one;
- the same commit always counts the same, so a retry of a release produces the
  same code — the code is a function of the commit, not of the run;
- two different commits cannot produce the same code, because their reachable
  sets have different sizes;
- the count is bounded by the history's length, so the code stays positive and
  far below Android's documented maximum of `2_100_000_000`. At the current
  history length (5611 commits on `main`) the code is about `10_005_611`; the
  history would have to reach two billion commits before the limit mattered.

Prereleases consume a code like any other release: `v0.2.3-rc.1` and
`v0.2.3-rc.7` are different commits, so they get different codes, and the
stable `v0.2.3` gets a higher one than both. This is the invariant the old
scheme violated, when `0.2.2-rc.1`, `0.2.2-rc.2` and `0.2.2` all mapped to
`2002` and Android refused the update that reused the code.

The counter file `config/release/version-code.txt` is deleted, and the
monotonicity check that used to read it now walks the tags that are already
merged into `main` and asserts that each of them owns a strictly lower code.
That check is what proves the rule against the real history rather than
against the rule's own reasoning.

The derivation lives in `scripts/release/release-versions.sh`, a shell script,
and the mapping from a tag to the strings each package format wants is in the
same file. The rest of `scripts/release_version.py` — the SemVer parser, the
prerelease classifier — is gone: semantic-release owns the version now.
What remains is the packaging mapping, and it is three parameter expansions:

| Value | Rule | Example |
|---|---|---|
| `version` | the tag without its leading `v` | `1.2.3-rc.1` |
| `package_version` | the numeric base (MSI accepts nothing else) | `1.2.3` |
| `linux_package_version` | the prerelease separator becomes `~` | `1.2.3~rc.1` |
| `prerelease` | whether the version carries a suffix | `true` |

The `~` form is what lets an RC sort below its stable release; RPM orders a
dash-less `0.2.2rc.1` *above* `0.2.2`, which blocked the RC-to-final upgrade
once. See `2026-12-07-fedora-prerelease-version-order.md`.

The tag is held to a strict SemVer 2.0.0 version before any of this mapping
happens. The shape the script used to accept — `1.2.3-`, `1.2.3-.`,
`1.2.3-rc..1`, `1.2.3-rc.` — is not a version any SemVer tool or package
manager agrees on, and a version that reaches a build becomes a file name, a
manifest string and an identifier in an update channel. Strict means: the core
is three numbers without leading zeros, a prerelease is a dot-separated list of
non-empty identifiers, and a numeric prerelease identifier has no leading zero
either. Build metadata (`1.2.3+meta`) is refused outright rather than truncated
silently: this pipeline publishes one version per release, and the formats it
writes (MSI, Deb, RPM) have no place for it.

The script also proves which release a tag is. The publisher may only build the
release `main` points at: the tagged commit has to be contained in `main`, and
no newer release tag may point at a commit that comes after it. Two release tags
on the same commit — a prerelease and its final version — are both current. This
is deliberately not "the tagged commit is `main`'s tip": `main` advances after
the tag is pushed, and failing the build of a tag that was correct when it was
created would strand its draft forever.

The application id and the signing certificate identity are unchanged.

## Rationale

The counter file was a manual step in an otherwise automatic pipeline, and it
was the one step whose failure produced a broken update rather than a failed
build. Replacing it with a function of the immutable commit history removes
the step and the class of failure with it: there is nothing to forget, and the
value is reproducible by anyone who checks out the commit.

The commit count was chosen over the alternatives because it is the only
candidate that satisfies all four required properties at once — identical for
retries, strictly increasing for later commits, positive and below the
Android maximum, and provably non-colliding with the published codes. A
timestamp would not be identical for retries in any meaningful sense (a rerun
minutes later differs) and would not survive a rebase. A hash would not be
ordered. The number of merges would not be strictly increasing across
releases that touch several branches.

The offset is what separates the new scheme from the published one. Without
it, the derived codes would be small numbers (5611 today) and would collide
with the published codes, because the published ones were already in that
range. With it, every derived code is above every published code, so the
transition is monotone across the rule change — a user who installed
`v0.2.3-rc.7` (code `2008`) can install the next release (code about
10 million) without reinstalling.

Shell rather than Python is the right size for what is left. The script
computes three string transformations and one integer, reads a tag and a SHA,
and writes its answers to `$GITHUB_OUTPUT`. A module with a test file was the
wrong size for it, and the tests that mattered — the mapping, the
monotonicity, the failure on a malformed tag — state the rules directly.

## Consequences

- `config/release/version-code.txt` and `scripts/release_version.py` are gone,
  and so is `scripts/tests/test_release_version.py`; its assertions live on in
  `scripts/tests/test_release_versions.py`, which covers the mapping, the
  rejection of a malformed tag, the `$GITHUB_OUTPUT` contract, the strict SemVer
  shape of an accepted version, the proof that a tag is the release `main`
  points at, and the four properties of the version code (determinism,
  monotonicity, being above the published codes, being below the Android
  maximum).
- The version code of a release is knowable before the release, from the tag's
  commit alone. That is what makes the monotonicity check against the merged
  tags possible.
- The release workflow asserts, on every release, that the new code is above
  the code of every earlier tag merged into `main`. A violation is a failed
  release, not a published APK.
- `config/docs/releases-snapshot.json` stays as a historical test fixture. It
  is not a live source of version truth: the authority is the tag, and the
  version code is a function of the tagged commit.
- A future change to the release history's length changes no code: the code
  depends on the count reachable from the commit, not on the count today.

## Links

- Issue #3637; parent #3584; epic #3576
- `scripts/release/release-versions.sh`
- `scripts/tests/test_release_versions.py`
- `.github/workflows/release.yml`
- `docs/decisions/2026-12-07-fedora-prerelease-version-order.md`
- `docs/decisions/2026-12-16-semantic-release-owns-the-version-tag-and-notes.md`
