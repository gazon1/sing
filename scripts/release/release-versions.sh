#!/usr/bin/env bash
# release-versions.sh — the version facts of a release, derived from its tag.
#
# Usage:
#   release-versions.sh <tag> [<sha>]            the facts of this release
#   release-versions.sh --version-code <sha>     only the Android version code
#   release-versions.sh --previous-tags <ref> [--exclude-tag <tag>]
#                                                 the earlier releases on <ref>
#   release-versions.sh --check-version-code <code> <ref> [--exclude-tag <tag>]
#                                                 the guard: <code> is above them
#   release-versions.sh --check-latest-release <tag> <ref>
#                                                 the guard: <tag> is the release
#                                                 <ref> points at
#
# The facts are:
#   version               the tag without its leading `v` (1.2.3, 1.2.3-rc.1)
#   version_code          the Android version code of the release
#   prerelease            true when the version carries a prerelease suffix
#   package_version       the MSI-safe numeric base (1.2.3-rc.1 -> 1.2.3)
#   linux_package_version the Debian/RPM form (1.2.3-rc.1 -> 1.2.3~rc.1)
#
# Why this file exists, and why it is shell:
#
# The version of a release is the TAG. semantic-release decides it, and this
# script only reads it. What is left is the mapping from one version to the
# strings the package formats want, and that mapping is three parameter
# expansions — a rule that a test can state in one line.
#
# The script used to be `scripts/release_version.py`, a Python module with 500
# lines and its own test file. It computed the same three strings, plus an
# Android counter that had to be advanced by hand in a committed file. The
# counter is gone: it is derived from the commit history now (see below), and
# the mapping is small enough that a module was the wrong size for it.
#
# The Android version code
#
#     version_code = 10_000_000 + (number of commits reachable from the commit)
#
# The offset is calibrated, not arbitrary: every version code this repository
# has actually published is below 10,000,000 (the published ones are 2001,
# 2002, 2003 and 2008 — the old scheme spelled the version out as
# major*1_000_000 + minor*1_000 + patch, which for the 0.x versions released so
# far stays below 1,000,000). The offset puts every future code above every
# published one, so an update always installs over the APK a user already has.
#
# The commit count is what makes the counter monotonic without a file to
# advance: a commit's reachable set contains its ancestors', so a later release
# commit always counts more than an earlier one — strictly more, because it
# contains at least itself. The same commit always counts the same, so a retry
# of a release produces the same code, and two different commits never share
# one.
#
# The guard
#
# The publisher proves the rule against the tags that are already on main: every
# earlier release must own a STRICTLY lower code. The one tag that is not an
# earlier release is the tag of the release being built — semantic-release has
# already pushed it, so it is already in main's history when the publisher
# starts, and comparing it with itself compares a code with itself. That is
# why the exclusion is an argument and not a rule: exactly one tag, named
# exactly, is left out; every other tag — a prerelease of another series
# included — stays in the set.
#
# One equality is allowed, and it is not an exception to the rule but a case
# the rule has to name: a prerelease and the stable version cut from the SAME
# commit own the same code, because the code is derived from the commit. The
# stable release of a prerelease is a normal release, not a reuse of a code,
# and blocking it would leave a user on the prerelease without a way to
# update. Every other equality is still a collision and stops the release.
#
# The second guard asks the other half of the same question: is the release
# being published the release `main` points at? A tag names a commit, and
# main moves on after the tag is pushed, so "the tagged commit is contained in
# main" is not the same statement as "the tag is the current release of main".
# The check is about the commit order of the release tags: a tag is current
# when no other release tag on the ref points at a commit that comes after it.
# Two tags on the SAME commit — a prerelease and its final version — are both
# current.
#
# The version
#
# The version is validated as a strict SemVer 2.0.0 version. The shape the
# pipeline used to accept (`1.2.3-`, `1.2.3-.`, `1.2.3-rc..1`, `1.2.3-rc.`)
# is not a version any SemVer tool or package manager agrees on, and a version
# that reaches a build becomes a file name, a manifest string and an
# identifier in an update channel. Build metadata is refused on purpose: this
# pipeline publishes one version per release, and the formats it writes (MSI,
# Deb, RPM) have no place for `+meta`.

set -euo pipefail

# The offset between the commit count and the Android version code. Every
# version code published before this rule is smaller than this number.
readonly VERSION_CODE_OFFSET=10000000

# The prerelease marker, in a variable: bash expands a `~` that stands in a
# parameter substitution's replacement word as the HOME directory, which would
# turn `1.2.3-rc.1` into `1.2.3/home/maxrc.1`.
readonly TILDE='~'

# A strict SemVer 2.0.0 version.
#
# Strict means: the core is three numeric identifiers without leading zeros,
# and the prerelease is a dot-separated list of non-empty identifiers of
# alphanumerics and hyphens, where a numeric identifier carries no leading
# zero either.
is_semver() {
  local version="$1" core prerelease part identifier
  local -a identifiers=()
  case "$version" in
    *+*) return 1 ;;
  esac
  core="${version%%-*}"
  if [[ "$core" =~ ^([0-9]+)\.([0-9]+)\.([0-9]+)$ ]]; then
    for part in "${BASH_REMATCH[1]}" "${BASH_REMATCH[2]}" "${BASH_REMATCH[3]}"; do
      case "$part" in
        0) continue ;;
        0*) return 1 ;;
      esac
    done
  else
    return 1
  fi
  if [[ "$version" != *-* ]]; then
    return 0
  fi
  prerelease="${version#*-}"
  # Every dot-separated identifier must be there and must not be empty.
  [[ "$prerelease" =~ ^[0-9A-Za-z-]+(\.[0-9A-Za-z-]+)*$ ]] || return 1
  # A NUMERIC identifier carries no leading zero: `rc.01` is not a version,
  # `rc.1` is. The rule is about the identifier that is made of digits and
  # of nothing else — `01a` and `01-alpha` are alphanumeric identifiers, and
  # SemVer 2.0.0 says nothing about a leading zero in them. The check is
  # therefore per identifier, not per prerelease: the old one looked at the
  # whole string and refused `1.2.3-01a`, which is a version.
  IFS='.' read -r -a identifiers <<< "$prerelease"
  for identifier in "${identifiers[@]}"; do
    case "$identifier" in
      ''|*[!0-9A-Za-z-]*) return 1 ;;
    esac
    if [[ "$identifier" =~ ^[0-9]+$ ]]; then
      case "$identifier" in
        0) continue ;;
        0*) return 1 ;;
      esac
    fi
  done
  return 0
}

# The version code of a commit: the offset plus the number of commits that
# commit can reach.
version_code_for() {
  local sha="$1" count
  count=$(git rev-list --count "$sha") || return 1
  echo $((VERSION_CODE_OFFSET + count))
}

# The release tags a new release has to be above: every release tag that is
# reachable from <ref>, except the tag of the release being built.
#
# The set is read once, and a git that cannot read it is a failure: a guard
# that silently checks nothing is a guard that passes everything.
previous_release_tags() {
  local ref="$1" exclude="${2:-}" tags tag
  tags=$(git tag --merged "$ref" 'v[0-9]*') || return 1
  while IFS= read -r tag; do
    [ -n "$tag" ] || continue
    if [ -n "$exclude" ] && [ "$tag" = "$exclude" ]; then
      continue
    fi
    printf '%s\n' "$tag"
  done <<< "$tags"
}

# The one case in which an earlier release may own the SAME version code as
# the release being published: the release is the stable version of a
# prerelease that was cut from the SAME commit.
#
# semantic-release cuts an RC and its final version from one commit, so both
# tags name that commit and own the same code. That is not a reuse of the
# code — it is the prerelease -> stable transition the update channel
# depends on, and blocking it would leave a user on the RC without a way to
# update.
#
# The equality is allowed only when ALL of it is true:
#   - the earlier tag is a prerelease;
#   - the release being published is a stable version;
#   - both are the same version, one of them with a prerelease suffix;
#   - both tags name the SAME commit.
#
# The commit is read, not assumed: two different commits that happened to count
# the same number of commits would be a collision, not a transition.
#
# 0 — the pair may share the code; 1 — it may not; 2 — the tags could not
# be resolved, and the caller stops the release.
stable_release_of_prerelease() {
  local previous_tag="$1" current_tag="$2"
  local previous_version current_version previous_sha current_sha
  previous_version="${previous_tag#v}"
  current_version="${current_tag#v}"
  # The release being published must be a stable version.
  case "$current_version" in
    '' | *-*) return 1 ;;
  esac
  is_semver "$current_version" || return 1
  # The earlier release must be a prerelease of that same version.
  case "$previous_version" in
    *-*) : ;;
    *) return 1 ;;
  esac
  is_semver "$previous_version" || return 1
  [ "${previous_version%%-*}" = "$current_version" ] || return 1
  # The same commit: the codes are equal because the tags name one commit.
  previous_sha=$(git rev-parse --verify --quiet "$previous_tag^{}") || return 2
  current_sha=$(git rev-parse --verify --quiet "$current_tag^{}") || return 2
  [ -n "$previous_sha" ] && [ -n "$current_sha" ] || return 2
  [ "$previous_sha" = "$current_sha" ] || return 1
  return 0
}

# The guard itself: the new code must be strictly above the code of every
# earlier release on <ref> — with the one exception the prerelease -> stable
# transition of one commit, which is checked by commit, not by tag name.
#
# A code that cannot be computed stops the release. A release that cannot prove
# it owns a new code must not claim one.
check_version_code() {
  local code="$1" ref="$2" exclude="${3:-}" tags tag previous pair
  tags=$(git tag --merged "$ref" 'v[0-9]*') || {
    echo "::error::could not read the release tags merged into $ref" >&2
    return 1
  }
  while IFS= read -r tag; do
    [ -n "$tag" ] || continue
    if [ -n "$exclude" ] && [ "$tag" = "$exclude" ]; then
      continue
    fi
    previous=$(version_code_for "$tag^{}") || {
      echo "::error::could not compute the version code of $tag" >&2
      return 1
    }
    if [ "$previous" -ge "$code" ]; then
      if [ "$previous" -eq "$code" ]; then
        # An equal code is the prerelease -> stable transition, and only that.
        pair=0
        stable_release_of_prerelease "$tag" "$exclude" || pair=$?
        case "$pair" in
          0)
            echo "$tag is the prerelease of $exclude from the same commit: the equal code $code is the prerelease -> stable transition"
            continue
            ;;
          2)
            echo "::error::could not resolve the commits of $tag and $exclude" >&2
            return 1
            ;;
        esac
      fi
      echo "::error::$tag already owns version code $previous, which is not lower than $code" >&2
      return 1
    fi
  done <<< "$tags"
  echo "version code $code is above every earlier release on $ref"
}

# The guard for the publisher: the tag being published is the release the ref
# points at.
#
# The tagged commit has to be contained in the ref, and no other release tag
# on the ref may point at a commit that comes after it. Two release tags on
# the SAME commit are both current — a prerelease and its final version can
# share one commit — so the comparison is about the commit order, never about
# the tag names.
check_latest_release() {
  local tag="$1" ref="$2" tags other
  git merge-base --is-ancestor "$tag^{}" "$ref" || {
    echo "::error::$tag is not contained in $ref" >&2
    return 1
  }
  tags=$(git tag --merged "$ref" 'v[0-9]*') || {
    echo "::error::could not read the release tags merged into $ref" >&2
    return 1
  }
  while IFS= read -r other; do
    [ -n "$other" ] || continue
    if [ "$other" = "$tag" ]; then
      continue
    fi
    if ! git merge-base --is-ancestor "$other^{}" "$tag^{}"; then
      echo "::error::$other is a newer release than $tag on $ref" >&2
      return 1
    fi
  done <<< "$tags"
  echo "$tag is the release $ref points at"
}

case "${1:-}" in
  --version-code)
    sha="${2:?usage: release-versions.sh --version-code <sha>}"
    version_code_for "$sha"
    ;;
  --previous-tags)
    ref="${2:?usage: release-versions.sh --previous-tags <ref> [--exclude-tag <tag>]}"
    shift 2
    exclude=""
    if [ "${1:-}" = "--exclude-tag" ]; then
      exclude="${2:?usage: release-versions.sh --previous-tags <ref> --exclude-tag <tag>}"
    fi
    previous_release_tags "$ref" "$exclude"
    ;;
  --check-version-code)
    code="${2:?usage: release-versions.sh --check-version-code <code> <ref> [--exclude-tag <tag>]}"
    ref="${3:?usage: release-versions.sh --check-version-code <code> <ref> [--exclude-tag <tag>]}"
    shift 3
    exclude=""
    if [ "${1:-}" = "--exclude-tag" ]; then
      exclude="${2:?usage: release-versions.sh --check-version-code <code> <ref> --exclude-tag <tag>}"
    fi
    check_version_code "$code" "$ref" "$exclude"
    ;;
  --check-latest-release)
    tag="${2:?usage: release-versions.sh --check-latest-release <tag> <ref>}"
    ref="${3:?usage: release-versions.sh --check-latest-release <tag> <ref>}"
    check_latest_release "$tag" "$ref"
    ;;
  '')
    echo "usage: release-versions.sh <tag> [<sha>]" >&2
    exit 2
    ;;
  *)
    tag="$1"
    # HEAD of the repository this script runs in. The workflow always passes
    # the sha explicitly, and an ambient GITHUB_SHA named a commit that the
    # repository at hand did not have: the same script answered one number on
    # a laptop and failed in CI, where GITHUB_SHA is the workflow's commit.
    sha="${2:-HEAD}"
    version="${tag#v}"

    # The shape the pipeline builds. A tag that is not a strict SemVer 2.0.0
    # version is not a release this pipeline can produce, and the release stops
    # here rather than passing a half-understood version to a build.
    case "$version" in
      *+*)
        echo "::error::$tag carries build metadata, which this pipeline does not publish" >&2
        exit 1
        ;;
    esac
    if ! is_semver "$version"; then
      echo "::error::$tag is not a strict SemVer 2.0.0 version this pipeline builds" >&2
      exit 1
    fi

    # MSI accepts the numeric base only: `0.2.1~rc.1` is rejected outright.
    package_version="${version%%-*}"

    # Debian and RPM both read `~` as "sorts before", which is what lets an RC
    # upgrade to its final release. RPM orders a dash-less `0.2.2rc.1` ABOVE
    # `0.2.2`, which blocked that upgrade once.
    linux_package_version="${version/-/$TILDE}"

    if [[ "$version" == *-* ]]; then prerelease=true; else prerelease=false; fi

    version_code="$(version_code_for "$sha")"

    # Written to $GITHUB_OUTPUT when there is one, and always printed: the
    # workflow reads the outputs, a test reads the stdout.
    {
      echo "version=$version"
      echo "version_code=$version_code"
      echo "prerelease=$prerelease"
      echo "package_version=$package_version"
      echo "linux_package_version=$linux_package_version"
    } | tee -a "${GITHUB_OUTPUT:-/dev/null}"
    ;;
esac
