#!/usr/bin/env python3
"""Run the pinned ktlint CLI on the explicitly selected staged/changed files."""
from __future__ import annotations

import argparse
import os
import pathlib
import shutil
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('files', nargs='*', help='Explicit Kotlin paths to check.')
    args = parser.parse_args(argv)
    files = [pathlib.Path(path).resolve() for path in args.files]
    files = [path for path in files if path.is_file()]
    if not files:
        print('ktlint-files: no Kotlin files to check.')
        return 0

    explicit = os.environ.get('KTLINT_BIN')
    binary = shutil.which(explicit or 'ktlint')
    if binary is None:
        print('ktlint is not installed — install the pinned tools with: mise install', file=sys.stderr)
        return 1

    command = [binary, '--reporter', 'plain', '--', *map(str, files)]
    result = subprocess.run(command, cwd=ROOT, check=False)
    if result.returncode:
        print('ktlint-files: ktlint failed. Fix formatting with: just ktlint-fix', file=sys.stderr)
    return result.returncode


if __name__ == '__main__':
    raise SystemExit(main(sys.argv[1:]))
