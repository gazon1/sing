#!/usr/bin/env python3
"""check-shell-inventory.py — every tracked shell entrypoint has a disposition.

Why this exists: issue #3355 asked for the repository's shell surface to shrink and
for every shell file that stays to have a documented reason. A document that is
written once and never checked drifts: the next shell file arrives, nothing notices,
and the inventory describes a tree that no longer exists.

So the inventory is a gate, not a document. Every tracked shell entrypoint must be
named in docs/architecture/shell-inventory.md — either by its own path or through
the directory the inventory groups it under.

Usage: python3 scripts/check-shell-inventory.py [--root DIR]
"""

from __future__ import annotations

import argparse
import pathlib
import subprocess
import sys

# The environment a git command must not inherit when it means *this* checkout.
# The answer belongs to the canon; this gate takes it from there.
_scripts_src = str(pathlib.Path(__file__).resolve().parent / "src")
if _scripts_src not in sys.path:
    sys.path.insert(0, _scripts_src)

from sgate.gatekit.gitenv import tree_env  # noqa: E402

INVENTORY = "docs/architecture/shell-inventory.md"

#: A shebang that makes a tracked file a shell entrypoint.
SHELL_SHEBANGS = ("bash", "/bin/sh", "/usr/bin/env sh", "/usr/bin/env bash")


def is_shell(path: pathlib.Path) -> bool:
    """Whether a tracked file is a shell entrypoint.

    Two kinds count: a tracked `*.sh` file, and a tracked file without a suffix
    whose shebang names a shell (`./gw`, `.githooks/pre-commit`).
    """
    if path.suffix == ".sh":
        return True
    try:
        first = path.read_text(encoding="utf-8", errors="replace").splitlines()[:1]
    except OSError:
        return False
    if not first or not first[0].startswith("#!"):
        return False
    return any(marker in first[0] for marker in SHELL_SHEBANGS)


def tracked_files(root: pathlib.Path) -> list[str]:
    result = subprocess.run(
        ["git", "-C", str(root), "ls-files"],
        capture_output=True,
        text=True,
        check=False,
        env=tree_env(),
    )
    if result.returncode != 0:
        print(f"check-shell-inventory.py: git ls-files failed in {root}", file=sys.stderr)
        raise SystemExit(2)
    return [line for line in result.stdout.splitlines() if line]


def listed_inventory(inventory_text: str, path: str) -> bool:
    """Whether the inventory names this file, directly or through a directory.

    A directory counts when any ancestor of the file is named: the inventory
    groups whole directories (".specify/scripts/bash/*.sh"), and a file three
    levels down is named by that group.
    """
    if path in inventory_text:
        return True
    for parent in pathlib.PurePosixPath(path).parents:
        if parent == pathlib.PurePosixPath("."):
            break
        if f"{parent}/" in inventory_text:
            return True
    return False


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", default=None, help="the checkout to inspect")
    args = parser.parse_args()

    root = (
        pathlib.Path(args.root).resolve()
        if args.root
        else pathlib.Path(__file__).resolve().parent.parent
    )
    inventory_path = root / INVENTORY
    if not inventory_path.is_file():
        print(f"check-shell-inventory.py: missing {INVENTORY}", file=sys.stderr)
        return 1
    inventory_text = inventory_path.read_text(encoding="utf-8")

    unlisted = [
        path
        for path in tracked_files(root)
        if is_shell(root / path) and not listed_inventory(inventory_text, path)
    ]
    if unlisted:
        for path in unlisted:
            print(
                f"ERROR: {path} is a tracked shell entrypoint and {INVENTORY} does not "
                "give it a disposition"
            )
        print("")
        print(
            f"check-shell-inventory.py: {len(unlisted)} shell entrypoint(s) without a disposition"
        )
        return 1
    print(f"check-shell-inventory.py: OK — every tracked shell entrypoint is listed in {INVENTORY}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
