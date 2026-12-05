#!/usr/bin/env python3
"""compare-test-selection.py — what the change to the selector changed.

The ADR claims a MEASUREMENT: over every tracked path of the repository the
new selector selects the same test classes as the old one, except for the
build files — which selected NOTHING before (the false empty #3371 was
measured on) and now select the build-file tree. A claim like that is worth
nothing without a way to make it again, and this script is that way.

    python3 scripts/compare-test-selection.py --base origin/main

The old selector is read from the history (`git show <base>:scripts/
test-impact-map.py`), so the comparison needs nothing but this checkout and
the history. Both versions are asked the same question about the SAME test
classes — the ones of this checkout — so the only thing that differs is the
selector.

The build files are the EXPECTED difference: they are named as such, they
are printed, and they do not fail the run. A difference that is not a build
file is a difference nobody planned for, and it fails.

Usage:
    python3 scripts/compare-test-selection.py [--base <ref>] [--paths <file>]

Exit codes: 0 only the expected differences, 1 an unexpected difference,
2 the comparison could not be made.
"""

from __future__ import annotations

import argparse
import importlib.util
import pathlib
import subprocess
import sys
from dataclasses import dataclass

ROOT = pathlib.Path(__file__).resolve().parent.parent
SCRIPTS_SRC = ROOT / 'scripts' / 'src'
SELECTOR = 'scripts/test-impact-map.py'

CLEAN = 0
FINDINGS = 1
UNREADABLE = 2


@dataclass(frozen=True)
class Difference:
    """One path whose selection is not the same in the two versions."""

    path: str
    before: tuple[str, ...]
    after: tuple[str, ...]


def _load(path: pathlib.Path, name: str):
    """A script with a dash in its name, as a module."""
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


def _base_selector(base: str) -> pathlib.Path:
    """The selector of [base], written where it can be imported."""
    written = subprocess.run(
        ['git', 'show', f'{base}:{SELECTOR}'],
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    if written.returncode != 0:
        print(
            f'compare-test-selection: cannot read {SELECTOR} at {base}: '
            f'{written.stderr.strip()}',
            file=sys.stderr,
        )
        raise SystemExit(UNREADABLE)
    target = ROOT / 'build' / 'tmp' / 'compare' / 'test-impact-map-base.py'
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(written.stdout, encoding='utf-8')
    return target


def _tracked_paths(paths_file: str | None) -> list[str]:
    """The tracked paths of the repository, or the ones the caller named."""
    if paths_file:
        listed = pathlib.Path(paths_file)
        return [
            line.strip()
            for line in listed.read_text(encoding='utf-8').splitlines()
            if line.strip()
        ]
    listed = subprocess.run(
        ['git', 'ls-files'],
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    if listed.returncode != 0:
        print(
            f'compare-test-selection: cannot list the tracked paths: {listed.stderr.strip()}',
            file=sys.stderr,
        )
        raise SystemExit(UNREADABLE)
    return [line for line in listed.stdout.splitlines() if line]


def _is_build_file(path: str, selector) -> bool:
    """Is this path a build file, by the rules of the selector itself?"""
    if path in selector.BUILD_ROOT_FILES:
        return True
    if path.startswith(selector.BUILD_AREAS):
        return True
    return path.rsplit('/', 1)[-1] in selector.BUILD_FILE_NAMES


def split(differences, selector):
    """The differences that were planned for, and the ones that were not."""
    expected = [d for d in differences if _is_build_file(d.path, selector)]
    unexpected = [d for d in differences if not _is_build_file(d.path, selector)]
    return expected, unexpected


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    parser.add_argument(
        '--base',
        default='origin/main',
        help='The revision the old selector is read from.',
    )
    parser.add_argument(
        '--paths',
        default=None,
        help='A file with the paths to compare (default: every tracked path).',
    )
    args = parser.parse_args(argv)

    if str(SCRIPTS_SRC) not in sys.path:
        sys.path.insert(0, str(SCRIPTS_SRC))

    base_path = _base_selector(args.base)
    old = _load(base_path, 'test_impact_map_base')
    new = _load(ROOT / SELECTOR, 'test_impact_map_current')
    # The base selector is read from a temporary file, so its own root points
    # at the temporary directory. The comparison runs against THIS checkout.
    old.ROOT = ROOT

    paths = _tracked_paths(args.paths)
    tests = new.test_classes()

    differences: list[Difference] = []
    for path in paths:
        before, _ = old.map_tests([path], tests)
        after, _ = new.map_tests([path], tests)
        if before != after:
            differences.append(Difference(path, tuple(before), tuple(after)))

    expected, unexpected = split(differences, new)

    print(f'{len(paths)} paths compared, {len(differences)} of them select differently.')
    for difference in expected:
        print(
            f'  build file: {difference.path} — '
            f'{len(difference.before)} classes before, {len(difference.after)} after',
        )
    for difference in unexpected:
        print(
            f'  UNEXPECTED: {difference.path} — '
            f'{len(difference.before)} classes before, {len(difference.after)} after',
        )
    if not differences:
        print('The selection is the same for every path.')
    if unexpected:
        print(
            f'{len(unexpected)} path(s) changed the selection without being a build file.',
        )
        return 1
    print(
        f'{len(expected)} build file(s) changed the selection — the expected exception.',
    )
    return 0


if __name__ == '__main__':
    raise SystemExit(main(sys.argv[1:]))
