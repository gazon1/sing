#!/usr/bin/env python3
"""Prove RPM orders prerelease versions below their final release."""

from __future__ import annotations

import subprocess
import sys
import tempfile
from pathlib import Path

NAME = "singularity-prerelease-order"
VERSIONS = ("0.2.2~rc.1", "0.2.2~rc.2", "0.2.2")


def run(args: list[str], *, cwd: Path | None = None) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        args,
        cwd=cwd,
        capture_output=True,
        text=True,
        check=False,
    )


def checked(args: list[str], *, cwd: Path | None = None) -> subprocess.CompletedProcess[str]:
    result = run(args, cwd=cwd)
    if result.returncode != 0:
        raise RuntimeError(f"{' '.join(args)} failed: {result.stderr.strip()}")
    return result


def spec_text(version: str) -> str:
    return (
        f"Name: {NAME}\n"
        f"Version: {version}\n"
        "Release: 1\n"
        "Summary: RPM prerelease ordering test\n"
        "License: MIT\n"
        "BuildArch: noarch\n"
        "%description\n"
        "RPM prerelease ordering test\n"
        "%files\n"
    )


def build_rpm(root: Path, version: str) -> Path:
    spec_dir = root / "SPECS"
    build_dir = root / "BUILD"
    rpm_dir = root / "RPMS"
    spec_dir.mkdir(parents=True, exist_ok=True)
    build_dir.mkdir(parents=True, exist_ok=True)
    rpm_dir.mkdir(parents=True, exist_ok=True)
    spec = spec_dir / f"{NAME}-{version}.spec"
    spec.write_text(spec_text(version), encoding="utf-8")
    checked(
        [
            "rpmbuild",
            "--define",
            f"_topdir {root}",
            "-bb",
            str(spec),
        ]
    )
    # The RPM names share the `0.2.2` prefix, so a `*version*` glob for the
    # stable build also matches both prereleases. Read the embedded VERSION and
    # keep the exact match instead of trusting the filename.
    matches = [
        path
        for path in sorted(rpm_dir.rglob("*.rpm"))
        if run(["rpm", "-qp", "--queryformat", "%{VERSION}", str(path)]).stdout.strip()
        == version
    ]
    if len(matches) != 1:
        raise RuntimeError(f"expected one RPM for {version}, found {len(matches)}")
    return matches[0]


def installed_version() -> str:
    result = checked(["rpm", "-q", "--qf", "%{VERSION}", NAME])
    return result.stdout.strip()


def main() -> int:
    with tempfile.TemporaryDirectory(prefix="rpm-prerelease-order-") as tmp:
        root = Path(tmp)
        built = {version: build_rpm(root, version) for version in VERSIONS}
        repo = root / "repo"
        repo.mkdir()
        for rpm in built.values():
            (repo / rpm.name).write_bytes(rpm.read_bytes())
        checked(["createrepo_c", "--database", "--outputdir", str(repo), str(repo)])
        checked(
            [
                "dnf",
                "install",
                "-y",
                str(built[VERSIONS[0]]),
            ]
        )
        if installed_version() != VERSIONS[0]:
            raise RuntimeError(f"expected {VERSIONS[0]}, got {installed_version()}")
        for version in VERSIONS[1:]:
            checked(
                [
                    "dnf",
                    "upgrade",
                    "-y",
                    f"{NAME}-{version}-1",
                    "--repofrompath",
                    f"prerelease-order,file://{repo}",
                    "--setopt=prerelease-order.gpgcheck=0",
                    "--setopt=prerelease-order.repo_gpgcheck=0",
                ]
            )
            if installed_version() != version:
                raise RuntimeError(f"expected {version}, got {installed_version()}")
    print("RPM prerelease order OK: rc.1 < rc.2 < stable")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except RuntimeError as exc:
        print(f"::error::{exc}", file=sys.stderr)
        raise SystemExit(1) from exc
