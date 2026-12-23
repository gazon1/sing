#!/usr/bin/env python3
"""compare-test-selection.py — what the change to the selector changed.

The ADR claims a MEASUREMENT: over every tracked path of the repository the
new selector selects the same test classes as the old one, except for the
paths the change was ABOUT — the build files, which selected NOTHING before
(the false empty #3371 was measured on) and now select the build-file tree,
and the production roots the inventory grew into, which selected nothing
before and now select the gates that can see them. A claim like that is
worth nothing without a way to make it again, and this script is that way.

    python3 scripts/compare-test-selection.py --base origin/main

The old selector is read from the history (`git show <base>:scripts/
test-impact-map.py`), so the comparison needs nothing but this checkout and
the history. Both versions are asked the same question about the SAME test
classes — the ones of this checkout — so the only thing that differs is the
selector.

A difference is EXPECTED when it is one of the planned kinds — a build file, a
production path that selected nothing before and selects the gates now, and a
production file the selector cannot read (a Java file, a resource) whose
selection the fallback widened. All of them are named as such, all of them
are printed, and none of them fails the run. A difference that is none of
them is a difference nobody planned for, and it fails.

The run also states the verdict the whole change exists for: every
production path of the repository selects AT LEAST one test class. A
production path that selects nothing is the false empty — the change looks
harmless and the gate that would have said otherwise never ran.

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


def _is_newly_covered(difference, selector) -> bool:
    """A production path the old selector selected NOTHING for.

    The inventory grew: the path is production code of the repository now,
    and the old selector did not know it — so a change to it selected
    nothing, which is the false empty this whole change exists to kill. A
    planned difference of this kind is exactly that: nothing before,
    something now. The other direction — something before, nothing now — is
    NOT planned, and stays a failure.
    """
    return (
        not difference.before
        and bool(difference.after)
        and selector._is_production(difference.path)
    )


def _coverage_kind(path: str, selector) -> str:
    """Why the new selector selects this path."""
    if not path.endswith('.kt'):
        # A production file that is not Kotlin is the fallback — the map
        # cannot narrow it, whether the file is in a tree or not.
        return 'the conservative fallback'
    return 'a production root the inventory covers'


def _is_widened_fallback(difference, selector) -> bool:
    """A production file the selector cannot read, and the fallback widened.

    The Kotlin rules name the classes a file declares and the scope it
    belongs to. Neither is available for a Java file or for a resource, so
    the selection falls back to the tests of the module that owns the file and
    of the modules that compile against it. The old selector named fewer
    classes — the gates of the tree — and the new one names those AND the
    tests of the module.

    A WIDENING on such a path is the planned difference: it is the direction
    that is safe (a selection that leaves a test out is the false empty), and
    it is the change this work was about. A narrowing is not planned, and it
    stays a failure.
    """
    path = difference.path
    if path.endswith('.kt') or not selector._is_production(path):
        return False
    return set(difference.before) <= set(difference.after)


def category(difference, selector) -> str | None:
    """The planned kind of this difference, or None when it is unplanned."""
    if _is_build_file(difference.path, selector):
        return 'a build file'
    if _is_newly_covered(difference, selector):
        return _coverage_kind(difference.path, selector)
    if _is_widened_fallback(difference, selector):
        return 'the fallback for a production file the selector cannot read'
    return None


def split(differences, selector):
    """The differences that were planned for, and the ones that were not."""
    expected = [d for d in differences if category(d, selector) is not None]
    unexpected = [d for d in differences if category(d, selector) is None]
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
    silent_production: list[str] = []
    for path in paths:
        before, _ = old.map_tests([path], tests)
        after, _ = new.map_tests([path], tests)
        if before != after:
            differences.append(Difference(path, tuple(before), tuple(after)))
        if new._is_production(path) and not after:
            silent_production.append(path)

    expected, unexpected = split(differences, new)

    print(f'{len(paths)} paths compared, {len(differences)} of them select differently.')
    for difference in expected:
        kind = category(difference, new)
        print(
            f'  {kind}: {difference.path} — '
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
            f'{len(unexpected)} path(s) changed the selection without being planned.',
        )
        return 1
    print(
        f'{len(expected)} path(s) changed the selection — the planned exceptions.',
    )
    if silent_production:
        for path in silent_production:
            print(f'  SILENT EMPTY: {path} — production code that selects nothing')
        print(
            f'{len(silent_production)} production path(s) select nothing — the false empty.',
        )
        return 1
    print('Every production path selects at least one test class.')
    return 0


if __name__ == '__main__':
    raise SystemExit(main(sys.argv[1:]))
