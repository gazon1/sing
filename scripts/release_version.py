#!/usr/bin/env python3
"""release_version — the version logic of `.github/workflows/release.yml`.

## Why this file exists

Six defects had to be fixed before `release.yml` could complete a release. Every one
of them was found by *running* the pipeline, because the logic lived in shell inside
a workflow file where nothing can unit-test it: the repository's own doctrine is that
orchestration belongs in shell and decisions belong in Python, and this was a decision.

The sharpest example is the packaging version. One tag spells three ways: the Android
version name is the tag (`0.2.2-rc.1`), MSI needs the numeric base (`0.2.2`), and RPM
and Debian need the `~` prerelease marker (`0.2.2~rc.1`) so an RC sorts below its final
release. Getting the Linux form wrong made DNF refuse the RC-to-stable upgrade.

So: the version logic that decides what a release is called, what its packages may be
named and which Android counter it consumes lives here, is covered by
`scripts/tests/test_release_version.py`, and the
workflow asks this module rather than doing it in bash. The shell left in
`release.yml` now runs something; it no longer decides anything.

## What it does not do

It does not build, sign or upload anything. It answers questions about version
*strings* and the one Android package-identity line the release needs to read.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path

#: `X.Y.Z` with an optional `-suffix`. The suffix may not contain another dash, which
#: is what makes the single substitution in `linux_package_version` below sufficient.
_VERSION_RE = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$")

#: The one line aapt2 dump badging prints that names the installed identity.
_APK_PACKAGE_RE = re.compile(
    r"^package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']+)'",
    re.MULTILINE,
)

ROOT = Path(__file__).resolve().parent.parent

#: The explicit counter shared by every release, prerelease and stable.
VERSION_CODE_FILE = ROOT / "config" / "release" / "version-code.txt"
VERSION_CODE_RELATIVE = "config/release/version-code.txt"

#: Android's documented maximum.
ANDROID_MAX_VERSION_CODE = 2_100_000_000

_GIT_ENV_VARS = ("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR")


class ReleaseVersionError(ValueError):
    """A version string the release pipeline cannot use."""


def git_env() -> dict[str, str]:
    """The caller's environment with Git's repository redirects removed."""
    env = dict(os.environ)
    for name in _GIT_ENV_VARS:
        env.pop(name, None)
    return env


@dataclass(frozen=True)
class ReleaseVersion:
    """A parsed, validated release version."""

    version: str
    """`X.Y.Z[-suffix]` with the optional leading `v` stripped."""

    version_code: int
    """Android `versionCode` from the explicit release counter."""

    prerelease: bool
    """True when a `-suffix` is present."""

    @property
    def base(self) -> str:
        """`X.Y.Z`, without the prerelease suffix."""
        return self.version.split("-", 1)[0]

    @property
    def suffix(self) -> str:
        """The prerelease suffix, or `''` for a plain release."""
        _, _, suffix = self.version.partition("-")
        return suffix

    @property
    def package_version(self) -> str:
        """The MSI-safe numeric version the shared `packageVersion` property carries.

        MSI accepts `X.Y.Z` only, so a prerelease tag has to lose its suffix here:
        `v0.2.1-rc.1` yields `0.2.1`. Linux packages do NOT use this string — they
        get `linux_package_version` per format, because RPM orders `0.2.1rc.1` ABOVE
        `0.2.1` and would refuse an RC-to-final upgrade. See
        `docs/decisions/2026-12-07-fedora-prerelease-version-order.md`.
        """
        return self.base

    @property
    def linux_package_version(self) -> str:
        """The Linux package version, with RPM's prerelease ordering marker.

        Both RPM and Debian's `UPSTREAM_VERSION` treat `~` as "sorts before":
        `0.2.2~rc.1 < 0.2.2~rc.2 < 0.2.2`. Replacing the dash with `~` (instead of
        dropping it) is what lets an RC upgrade to its final release.
        """
        return self.version.replace("-", "~")


@dataclass(frozen=True)
class ApkIdentity:
    """The package identity Android uses to decide whether an update is allowed."""

    package_name: str
    version_code: int
    version_name: str


def validate_version_code(version_code: int) -> int:
    """The Android versionCode must be positive and within the platform limit."""
    if version_code <= 0:
        raise ReleaseVersionError(f"versionCode {version_code} must be positive")
    if version_code > ANDROID_MAX_VERSION_CODE:
        raise ReleaseVersionError(
            f"versionCode {version_code} exceeds Android's maximum {ANDROID_MAX_VERSION_CODE}"
        )
    return version_code


def read_version_code(path: Path = VERSION_CODE_FILE) -> int:
    """Read the explicit counter that every release consumes once."""
    try:
        raw = path.read_text(encoding="utf-8").strip()
    except OSError as exc:
        raise ReleaseVersionError(f"cannot read version code from {path}: {exc}") from exc
    if not raw.isdigit():
        raise ReleaseVersionError(f"{path} must contain one positive integer, got {raw!r}")
    return validate_version_code(int(raw))


def _semver(raw: str) -> tuple[str, bool]:
    version = raw[1:] if raw.startswith("v") else raw
    if not _VERSION_RE.match(version):
        raise ReleaseVersionError(f"{raw!r} is not X.Y.Z[-suffix]")
    return version, "-" in version


def legacy_version_code(raw: str) -> int:
    """The old arithmetic, used only to compare tags created before the counter."""
    version, _ = _semver(raw)
    major, minor, patch = (int(part) for part in version.split("-", 1)[0].split("."))
    return validate_version_code(major * 1_000_000 + minor * 1_000 + patch)


def parse(raw: str, version_code: int | None = None) -> ReleaseVersion:
    """Parse a tag and attach the explicit release counter.

    Accepts an optional leading `v`, so `v0.2.1-rc.1` and `0.2.1-rc.1` are the same
    version. Raises [ReleaseVersionError] with a message meant for a CI log.
    """
    version, prerelease = _semver(raw)
    code = read_version_code() if version_code is None else validate_version_code(version_code)
    return ReleaseVersion(version=version, version_code=code, prerelease=prerelease)


def parse_apk_badging(text: str) -> ApkIdentity:
    """Read the package identity from aapt2 dump badging output.

    A missing package line is an error rather than an empty identity: the caller is
    about to publish the file, and an APK whose package line cannot be read is not a
    file this pipeline knows how to update in place.
    """
    match = _APK_PACKAGE_RE.search(text)
    if match is None:
        raise ReleaseVersionError(
            "aapt2 output has no package: name=... versionCode=... versionName=... line"
        )
    return ApkIdentity(
        package_name=match.group(1),
        version_code=int(match.group(2)),
        version_name=match.group(3),
    )


def verify_apk(
    identity: ApkIdentity,
    tag: str,
    package_name: str,
    version_code: int | None = None,
) -> None:
    """Assert that the APK can update the package this release claims to be.

    The application id and signing certificate decide whether Android treats the file
    as an update at all; the version code decides whether it is newer. The certificate
    is checked by apksigner in the workflow, where the repository variable lives.
    """
    version = parse(tag, version_code)
    if identity.package_name != package_name:
        raise ReleaseVersionError(
            f"APK package is {identity.package_name!r}, expected {package_name!r}"
        )
    if identity.version_name != version.version:
        raise ReleaseVersionError(
            f"APK versionName is {identity.version_name!r}, tag says {version.version!r}"
        )
    if identity.version_code != version.version_code:
        raise ReleaseVersionError(
            f"APK versionCode is {identity.version_code}, tag maps to {version.version_code}"
        )


def verify_upgrade(current_code: int, previous_codes: list[int]) -> int | None:
    """Refuse a release that reuses or lowers any previous Android versionCode."""
    current = validate_version_code(current_code)
    valid_previous = [validate_version_code(code) for code in previous_codes]
    if not valid_previous:
        return None
    highest = max(valid_previous)
    if current <= highest:
        raise ReleaseVersionError(
            f"versionCode {current} is not greater than the previous release code {highest}"
        )
    return highest


def _git_tags(ref: str, repo: Path = ROOT) -> list[str]:
    result = subprocess.run(
        ["git", "-C", str(repo), "tag", "--merged", ref],
        capture_output=True,
        text=True,
        env=git_env(),
        check=False,
    )
    if result.returncode != 0:
        raise ReleaseVersionError(f"git tag --merged {ref} failed: {result.stderr.strip()}")
    return [line for line in result.stdout.splitlines() if line]


def _code_for_tag(tag: str, repo: Path = ROOT) -> int | None:
    try:
        _semver(tag)
    except ReleaseVersionError:
        return None
    target = f"{tag}:{VERSION_CODE_RELATIVE}"
    exists = subprocess.run(
        ["git", "-C", str(repo), "cat-file", "-e", target],
        capture_output=True,
        text=True,
        env=git_env(),
        check=False,
    )
    if exists.returncode != 0:
        try:
            return legacy_version_code(tag)
        except ReleaseVersionError:
            return None
    result = subprocess.run(
        ["git", "-C", str(repo), "show", target],
        capture_output=True,
        text=True,
        env=git_env(),
        check=False,
    )
    if result.returncode != 0:
        raise ReleaseVersionError(f"cannot read {target}: {result.stderr.strip()}")
    raw = result.stdout.strip()
    if not raw.isdigit():
        raise ReleaseVersionError(f"{target} must contain one positive integer, got {raw!r}")
    return validate_version_code(int(raw))


def verify_history(
    tag: str,
    exclude_tag: str,
    ref: str = "origin/main",
    repo: Path = ROOT,
) -> int | None:
    """Compare this tag's counter with every earlier tag merged into ref."""
    _semver(tag)
    current = read_version_code(repo / VERSION_CODE_RELATIVE)
    previous = [
        code
        for tagged in _git_tags(ref, repo)
        if tagged != exclude_tag
        if (code := _code_for_tag(tagged, repo)) is not None
    ]
    return verify_upgrade(current, previous)


def rpm_embedded(version_field: str, release_field: str) -> str:
    """Reconstruct the version of a built RPM from its two metadata fields.

    `RELEASE` is jpackage's default packaging revision, not part of the version: an
    rpm built from `0.2.1` reports `0.2.1-1`. Appending it unconditionally made every
    plain release fail its own version check. A RELEASE that is not the default still
    counts, so a package whose revision was tampered with cannot pass as the tag.
    """
    if release_field and release_field != "1":
        return f"{version_field}-{release_field}"
    return version_field


def deb_embedded(deb_version: str) -> str:
    """Reconstruct the version of a built .deb.

    Compose Desktop appends no Debian revision, so the field is used as-is apart from
    a trailing `-<digits>` that some tooling adds; stripping it keeps the comparison
    against what the package declares rather than against its packaging revision.
    """
    return re.sub(r"-[0-9].*$", "", deb_version)


def verify(fmt: str, embedded: str, tag: str) -> None:
    """Assert that a built package declares the version its tag names.

    Raises [ReleaseVersionError] on a mismatch. The expected string is derived from
    the tag rather than passed in, so packaging and verification cannot drift apart
    by construction — the previous shell computed the two in different steps and they
    already disagreed once.
    """
    version = parse(tag)
    expected = version.linux_package_version if fmt in {"deb", "rpm"} else version.package_version
    if embedded != expected:
        raise ReleaseVersionError(
            f"{fmt} declares version {embedded!r} but tag {tag!r} maps to {expected!r} for this format"
        )


def manifest(version: ReleaseVersion, files: list[str]) -> str:
    """Render `MANIFEST.txt` for a release.

    `files` must be non-empty: this file exists to name what shipped, and a manifest
    listing nothing is worse than no manifest, because it reads like one.
    """
    if not files:
        raise ReleaseVersionError("no artifacts to describe — the manifest would name nothing")
    return (
        f"version={version.version}\n"
        f"version_code={version.version_code}\n"
        f"prerelease={'true' if version.prerelease else 'false'}\n"
        f"files={' '.join(sorted(files))}\n"
    )


def _cmd_parse(args: argparse.Namespace) -> int:
    try:
        version = parse(args.raw, args.version_code)
    except ReleaseVersionError as exc:
        # A `::error::` line, not a traceback: this runs in a CI log, and the reader
        # needs the sentence, not a stack. Callers that use command substitution in an
        # `eval` would otherwise swallow the non-zero exit and proceed with empty
        # variables — which is how a rejected version turns into a release.
        print(f"::error::{exc}")
        return 1
    if args.json:
        json.dump(
            {
                "version": version.version,
                "version_code": version.version_code,
                "prerelease": version.prerelease,
                "package_version": version.package_version,
                "linux_package_version": version.linux_package_version,
            },
            sys.stdout,
        )
        sys.stdout.write("\n")
    else:
        # `key=value` lines, for `eval "$(...)"` and for `$GITHUB_OUTPUT`.
        sys.stdout.write(f"version={version.version}\n")
        sys.stdout.write(f"version_code={version.version_code}\n")
        sys.stdout.write(f"prerelease={'true' if version.prerelease else 'false'}\n")
        sys.stdout.write(f"package_version={version.package_version}\n")
        sys.stdout.write(f"linux_package_version={version.linux_package_version}\n")
    return 0


def _cmd_verify(args: argparse.Namespace) -> int:
    try:
        verify(args.format, args.embedded, args.tag)
    except ReleaseVersionError as exc:
        print(f"::error::{exc}")
        return 1
    parsed = parse(args.tag)
    expected = (
        parsed.linux_package_version if args.format in {"deb", "rpm"} else parsed.package_version
    )
    print(f"embedded {args.format} version: {args.embedded}")
    print(f"expected from tag '{args.tag}': {expected}")
    return 0


def _cmd_manifest(args: argparse.Namespace) -> int:
    try:
        version = parse(args.tag)
        text = manifest(version, args.files)
    except ReleaseVersionError as exc:
        print(f"::error::{exc}")
        return 1
    sys.stdout.write(text)
    return 0


def _cmd_verify_apk(args: argparse.Namespace) -> int:
    try:
        identity = parse_apk_badging(Path(args.badging).read_text(encoding="utf-8"))
        verify_apk(identity, args.tag, args.package)
    except (OSError, ReleaseVersionError) as exc:
        print(f"::error::{exc}")
        return 1
    print(
        f"APK identity: {identity.package_name} versionCode={identity.version_code} "
        f"versionName={identity.version_name}"
    )
    return 0


def _cmd_verify_upgrade(args: argparse.Namespace) -> int:
    try:
        previous = verify_upgrade(args.version_code, args.previous)
    except ReleaseVersionError as exc:
        print(f"::error::{exc}")
        return 1
    if previous is None:
        print("Android versionCode: no previous release to compare against")
    else:
        print(f"Android versionCode {args.version_code} is greater than the previous {previous}")
    return 0


def _cmd_verify_history(args: argparse.Namespace) -> int:
    try:
        previous = verify_history(args.tag, args.exclude_tag, args.ref)
        current = read_version_code()
    except ReleaseVersionError as exc:
        print(f"::error::{exc}")
        return 1
    if previous is None:
        print("Android versionCode: no earlier merged tag to compare against")
    else:
        print(f"Android versionCode {current} is greater than every earlier tag (max {previous})")
    return 0


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="release_version", description=__doc__.splitlines()[0])
    sub = ap.add_subparsers(dest="command", required=True)

    p_parse = sub.add_parser("parse", help="validate a version and print what the release needs")
    p_parse.add_argument("raw", help="tag name or version, e.g. v0.2.1-rc.1")
    p_parse.add_argument(
        "--version-code",
        type=int,
        help="override the explicit counter file (tests and diagnosis only)",
    )
    p_parse.add_argument("--json", action="store_true", help="emit JSON instead of key=value lines")
    p_parse.set_defaults(func=_cmd_parse)

    p_verify = sub.add_parser("verify", help="check a built package against its tag")
    p_verify.add_argument("--format", required=True, choices=("deb", "rpm", "apk"))
    p_verify.add_argument("--embedded", required=True, help="the version the package declares")
    p_verify.add_argument("--tag", required=True, help="the tag that was built")
    p_verify.set_defaults(func=_cmd_verify)

    p_manifest = sub.add_parser("manifest", help="render MANIFEST.txt to stdout")
    p_manifest.add_argument("--tag", required=True)
    p_manifest.add_argument(
        "--file", dest="files", action="append", required=True, help="repeat per artifact"
    )
    p_manifest.set_defaults(func=_cmd_manifest)

    p_apk = sub.add_parser("verify-apk", help="check the package identity in an APK")
    p_apk.add_argument("--badging", required=True, help="path to aapt2 dump badging output")
    p_apk.add_argument("--tag", required=True)
    p_apk.add_argument("--package", required=True, help="the application id the update must keep")
    p_apk.set_defaults(func=_cmd_verify_apk)

    p_upgrade = sub.add_parser("verify-upgrade", help="check two explicit version codes")
    p_upgrade.add_argument("--version-code", type=int, required=True)
    p_upgrade.add_argument(
        "--previous", type=int, action="append", default=[], help="repeat for each earlier code"
    )
    p_upgrade.set_defaults(func=_cmd_verify_upgrade)

    p_history = sub.add_parser(
        "verify-history", help="check the counter against every earlier merged tag"
    )
    p_history.add_argument("--tag", required=True)
    p_history.add_argument("--exclude-tag", required=True)
    p_history.add_argument("--ref", default="origin/main")
    p_history.set_defaults(func=_cmd_verify_history)

    args = ap.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
