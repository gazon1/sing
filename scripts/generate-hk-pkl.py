#!/usr/bin/env python3
"""generate-hk-pkl.py — keep hk.pkl's pinned hk version in lockstep with mise.toml.

Why this exists
---------------
`hk.pkl` is the single source of the hook configuration, and it amends the
hk configuration package of one specific hk version. That version is pinned in
`mise.toml`, the file mise installs from: a config that amends a different
hk than the machine runs is checked by a different tool than the one that
will run the commit.

So this keeps the two in lockstep. It edits the `amends` line of the
committed file in place — it does not regenerate `hk.pkl`, which is
maintained by hand. The edit has to be idempotent: a hook that runs this on
every checkout must not leave a dirty tree behind, and a second run must find
the version it just wrote.

Usage: python3 scripts/generate-hk-pkl.py

Exit codes: 0 — the file is in lockstep; 1 — it could not be put there.
"""

from __future__ import annotations

import pathlib
import re
import subprocess
import sys

#: The pinned hk version, as it is written down in `mise.toml`.
MISE_VERSION = re.compile(r'^\s*hk\s*=\s*"([^"]+)"', re.MULTILINE)

#: The line of `hk.pkl` that names the hk version the config amends.
AMENDS = re.compile(
    r'amends "package://github\.com/jdx/hk/releases/download/v[^/]+/hk@[^#]+#/Config\.pkl"'
)


def repository_root() -> pathlib.Path:
    """The checkout this script runs in.

    @return the root of the checkout, as git reports it.
    """
    result = subprocess.run(
        ['git', 'rev-parse', '--show-toplevel'],
        capture_output=True,
        text=True,
        check=False,
    )
    if result.returncode != 0:
        return pathlib.Path(__file__).resolve().parent.parent
    return pathlib.Path(result.stdout.strip())


def pinned_version(mise_toml: pathlib.Path) -> str:
    """The hk version `mise.toml` pins.

    @param mise_toml the toolchain file.
    @return the pinned version.
    @raise ValueError when the file pins no hk version.
    """
    match = MISE_VERSION.search(mise_toml.read_text(encoding='utf-8'))
    if match is None:
        raise ValueError('Could not find pinned hk version in mise.toml')
    return match.group(1)


def amends_line(version: str) -> str:
    """The `amends` line that pins a version.

    @param version the hk version to name.
    @return the line, as it belongs in `hk.pkl`.
    """
    return (
        'amends "package://github.com/jdx/hk/releases/download/'
        f'v{version}/hk@{version}#/Config.pkl"'
    )


def sync(hk_pkl: pathlib.Path, version: str) -> None:
    """Put the version into the file's `amends` line.

    Exactly one line is replaced: zero means the file is not the shape this
    script knows, and more than one means the file has two versions in it —
    either way, a guess is worse than a refusal.

    @param hk_pkl the committed config.
    @param version the hk version to pin.
    @raise ValueError when the file does not hold exactly one `amends` line.
    """
    text = hk_pkl.read_text(encoding='utf-8')
    new, count = AMENDS.subn(amends_line(version), text)
    if count != 1:
        raise ValueError(f'expected exactly one amends line, found {count}')
    hk_pkl.write_text(new, encoding='utf-8')


def main() -> int:
    """Keep the config in lockstep with the pin.

    @return the exit code: 0 when the file is in lockstep, 1 otherwise.
    """
    root = repository_root()
    try:
        version = pinned_version(root / 'mise.toml')
        sync(root / 'hk.pkl', version)
    except (OSError, ValueError) as exc:
        print(exc, file=sys.stderr)
        return 1

    text = (root / 'hk.pkl').read_text(encoding='utf-8')
    if f'hk@{version}#/' not in text:
        print(
            f'hk.pkl version is not in lockstep with mise.toml ({version})',
            file=sys.stderr,
        )
        return 1

    print(f'hk.pkl version synced to hk {version}')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
