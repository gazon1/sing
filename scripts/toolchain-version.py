#!/usr/bin/env python3
"""toolchain-version.py — the active version of a tool, as mise resolves it.

`mise.toml` is the one place the gate tooling's versions are written down: mise
installs them, on a developer machine and on a runner, so the local run and the
CI run of the same gate use the same bytes.

The caller needs the version mise will actually use, not the spelling in the
file. A request such as `latest` is resolved by mise to a concrete installed
version; reading the TOML directly would either reject it or return a value the
caller cannot install. Keep this reader thin: mise owns resolution.

Usage:
    python3 scripts/toolchain-version.py <tool>

Exit code: 0 and the version on stdout; 1 when mise cannot resolve the tool.
"""

from __future__ import annotations

import pathlib
import subprocess
import sys

CLEAN = 0
VALIDATION_FAILURE = 1


def pinned_version(tool: str) -> str:
    """The version mise resolves for `tool`.

    Raises ValueError when mise is missing, the tool is not configured, or
    mise returns no concrete version.
    """
    try:
        result = subprocess.run(
            ["mise", "current", tool],
            capture_output=True,
            text=True,
            check=False,
        )
    except OSError as exc:
        raise ValueError(f"mise cannot be run: {exc}") from exc
    if result.returncode != 0:
        detail = (result.stderr or result.stdout).strip() or "mise returned no answer"
        if "not found" in detail.lower() or "not pinned" in detail.lower():
            raise ValueError(f"{tool} is not pinned in mise: {detail}")
        raise ValueError(f"mise cannot resolve {tool}: {detail}")
    version = result.stdout.strip()
    if not version or "\n" in version:
        raise ValueError(f"mise did not return one version for {tool}")
    return version


def main(argv: list[str]) -> int:
    if len(argv) != 1:
        print(f"usage: {pathlib.Path(__file__).name} <tool>", file=sys.stderr)
        return VALIDATION_FAILURE
    try:
        version = pinned_version(argv[0])
    except ValueError as exc:
        print(f"toolchain-version: {exc}", file=sys.stderr)
        return VALIDATION_FAILURE
    print(version)
    return CLEAN


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
