#!/usr/bin/env python3
"""check-slow-tests-ran.py — every `@Tag("slow")` class ran in the full suite.

What went wrong
---------------
`McpServerEndToEndTest.create_task_then_read_task_returns_same_title()`
failed in `:mcp-server:test` on `main` — and had been failing since the
read surface changed the shape of its answer (4e6e4d62). The class is
tagged `@Tag("slow")`, and the default test run excludes `slow`, so the
breakage sat in the tree through several merges and was discovered by CI.

That is the shape of the failure: a test that the local loop never runs
is a test whose breakage nobody local ever sees. The suite is green
locally, the suite is red in CI, and the two disagree about what the
suite is.

The rule
--------
A class tagged `@Tag("slow")` is a class the full run (`-Ptest.population=full`)
owes the reader. It must appear in the JUnit report of the run, and none
of its tests may be skipped.

This is the second half of the run-floor gate. `check-test-runs.py`
requires the `fast` classes to have run, because `fast` is what a local
run executes; requiring `slow` there would fail every local run, since
the absent-`-Ptest.tags` default is `excludeTags("slow")`. So the two
tags are checked in the two places that can see them: `fast` in the run
floor, `slow` here, against the report the full run produced.

No report is not a pass
-----------------------
If a results directory is missing, the gate fails. "I could not find the
report, so there is nothing to complain about" is the vacuous green this
repository keeps paying for; a missing report is reported as a missing
report.

Usage:
    ./gw writeTestTaskModel                            # live model first
    python3 scripts/check-slow-tests-ran.py            # report
    python3 scripts/check-slow-tests-ran.py --quiet
"""

from __future__ import annotations

import os
import pathlib
import re
import sys

import click

# This script must resolve `sgate` against *this* checkout: an editable
# install of a sibling worktree is a different tree under the same name.
_SCRIPTS_SRC = str(pathlib.Path(__file__).resolve().parent / 'src')
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)
import workflow_gradle as wg  # noqa: PLC0415 — scripts are not a package
from scanners.source_text import strip_code
from sgate.commands.base import run
from sgate.gatekit.gradle import (
    read_test_result_manifest,
    read_test_task_model,
    results_in_window,
)
from traceability.junit_xml import JUNIT_READ_ERRORS, parse_junit_file_raw

CLEAN = 0
VALIDATION_FAILURE = 1

ROOT = pathlib.Path(__file__).resolve().parent.parent

def source_reports(root: pathlib.Path, since: float | None = None) -> dict[str, tuple[str, ...]]:
    """Map the full profile's live source roots to their actual report directories."""
    model = read_test_task_model(root)
    tasks = wg.profile_tasks("full", root / "config/test-profiles.properties")
    mapped: dict[str, set[str]] = {}
    for name in tasks:
        task = model.get(f":{name}")
        if task is None or not task.enabled or task.kind != "jvm":
            raise RuntimeError(f"full profile task {name} is absent or disabled in the Gradle model")
        for source in task.roots:
            reports = mapped.setdefault(source, set())
            for report in task.reports:
                if since is not None:
                    directory = root / report
                    manifest = read_test_result_manifest(directory) or {}
                    actual = manifest.get("taskPath", "")
                    actual_task = model.get(actual)
                    if actual_task is None or report not in actual_task.reports:
                        continue
                    if not results_in_window(root, actual, directory, since):
                        continue
                reports.add(report)
    return {source: tuple(sorted(reports)) for source, reports in mapped.items()}


#: The fewest slow classes the check must look at. It is a backstop, not the
#: completeness guard: a module dropping out of the mapping is caught by
#: `unmapped_slow_classes`, which compares the mapping with the repository.
#: This floor catches the case where the gate is looking at a tree it does
#: not understand at all.
MIN_SLOW_CLASSES = 10


def _scanner():
    """The repository's test scanner — one implementation of "is this a test?".

    The scanner lives next to this script (`scripts/scanning.py`), which is
    `sys.path[0]` when the script is run directly and is not when a test
    loads it by path. The directory is put on the path here, the same way
    `check-test-runs.py` does it, so the scanner is one implementation in
    every caller.
    """
    scripts_dir = str(pathlib.Path(__file__).resolve().parent)
    added = scripts_dir not in sys.path
    if added:
        sys.path.insert(0, scripts_dir)
    try:
        import scanning  # noqa: PLC0415 — imported late so the error names the cause
    finally:
        if added:
            sys.path.remove(scripts_dir)
    return scanning


#: The tag that makes a class slow. A slow class carries the primary tag
#: `slow` — that is the one the full population (`-Ptest.population=full`) selects
#: it by — and, since 2026-10-22, a second tag from a dictionary: `slow:konsist`,
#: `slow:migration`, `slow:data`, `slow:compose`, `slow:load`, `slow:platform`. The sub-tag
#: says what is slow; the primary tag says that the class is.
SLOW_TAG = "slow"


def is_slow(tags: list[str]) -> bool:
    """Whether these class-level tags make the class slow.

    The check is on the *presence* of the primary tag, not on the nearest
    annotation: a class whose last annotation is `@Tag("slow:konsist")` is
    still a class that the full population runs, and reading only the
    nearest tag made it invisible to this rule. That is not a theoretical gap
    — it is what the gate reported on the day the sub-tags landed: 4 slow
    classes out of 100, and a CI step that failed on every run.

    The primary tag alone decides, and that is the repository's rule: CI selects
    on `fast`/`slow`, so a sub-tag never replaces the primary one — a class
    carrying only `slow:konsist` is in no CI run at all. `TestTagCoverageTest`
    reports that for the source sets it scans; requiring such a class in the
    report of a run that selects on the primary tag would be this rule
    inventing a failure that another rule already owns.
    """
    return SLOW_TAG in tags


def reported_suites(results_dir: pathlib.Path) -> dict[str, int]:
    """Class name -> number of skipped tests, from the JUnit report."""
    suites: dict[str, int] = {}
    if not results_dir.is_dir():
        return suites
    for xml in sorted(results_dir.glob('**/*.xml')):
        try:
            root = parse_junit_file_raw(xml)
        except JUNIT_READ_ERRORS:
            continue
        if root.tag != 'testsuite':
            continue
        if int(root.get('tests', 0) or 0) == 0:
            continue
        # KMP's suite display name may omit the package, while each testcase
        # has the JVM class name. Gradle also uses that name in its XML filename.
        cases = root.findall('testcase')
        classes = {case.get('classname', '').split('[')[0] for case in cases if case.get('classname')}
        if len(classes) <= 1:
            name = next(iter(classes), xml.stem.removeprefix('TEST-').split('[')[0])
            suites[name] = suites.get(name, 0) + int(root.get('skipped', 0) or 0)
        else:
            for case in cases:
                name = case.get('classname', '').split('[')[0]
                if name:
                    suites[name] = suites.get(name, 0) + (case.find('skipped') is not None)
    return suites


def test_roots(tree: pathlib.Path) -> list[pathlib.Path]:
    """Every test source root the tree has, nested projects included.

    A nested Gradle project is a module like any other: `tools/*` are
    included builds, and a slow class in one of them runs nowhere in CI —
    the same hole the mapping once had in two top-level modules.
    """
    roots: set[pathlib.Path] = set()
    if (tree / "build/test-task-model/model.tsv").is_file():
        roots.update(tree / path for row in read_test_task_model(tree).values() if row.kind == "source" for path in row.roots)
    for dirpath, dirnames, filenames in os.walk(tree):
        dirnames[:] = [d for d in dirnames if d not in ('build', 'build-cache', '.gradle', '.git', '.gradle-user-home')]
        if 'build.gradle.kts' not in filenames:
            continue
        sources = pathlib.Path(dirpath) / 'src'
        if not sources.is_dir():
            continue
        for candidate in sorted(sources.iterdir()):
            if not candidate.is_dir():
                continue
            if not (candidate.name.endswith('Test') or candidate.name == 'test'):
                continue
            kotlin = candidate / 'kotlin'
            if kotlin.is_dir():
                roots.add(kotlin)
    return sorted(roots)


def unmapped_slow_classes(root: pathlib.Path, mapped: set[str]) -> list[str]:
    """The slow classes that live in a root the mapping does not cover.

    The rule says *every* slow class. A root that is not in the mapping is a
    root whose slow classes nobody checks, so the gate reports them by name
    rather than counting them somewhere and hoping.
    """
    scanner = _scanner()
    unmapped: list[str] = []
    for source_root in test_roots(root):
        try:
            relative = str(source_root.relative_to(root))
        except ValueError:
            continue
        for source_file in sorted(source_root.rglob('*Test.kt')):
            if any(source_file.relative_to(root).is_relative_to(candidate) for candidate in mapped):
                continue
            source = source_file.read_text(encoding='utf-8', errors='replace')
            for name in scanner.test_classes_in(source):
                if is_slow(scanner.read_tags(source, name)):
                    unmapped.append(f'{relative}:{name}')
    return sorted(set(unmapped))


def find_problems(root: pathlib.Path, mapping: dict[str, tuple[str, ...]] | None = None) -> tuple[list[str], list[str]]:
    """The slow classes that did not run, and the ones that were skipped."""
    problems: list[str] = []
    checked: list[str] = []

    mapping = source_reports(root) if mapping is None else mapping
    candidates: dict[pathlib.Path, set[str]] = {}
    for source_rel, results_dirs in mapping.items():
        for source_file in (root / source_rel).rglob('*Test.kt'):
            candidates.setdefault(source_file, set()).update(results_dirs)
    scanner = _scanner()
    reports = {
        directory: reported_suites(root / directory)
        for directory in {directory for dirs in candidates.values() for directory in dirs}
    }
    for source_file, directories in sorted(candidates.items()):
        source = source_file.read_text(encoding='utf-8', errors='replace')
        names = {name for name in scanner.test_classes_in(source) if is_slow(scanner.read_tags(source, name))}
        if not names:
            continue
        package = re.search(r"(?m)^\s*package\s+([\w.]+)", strip_code(source))
        prefix = f"{package.group(1)}." if package else ""
        expected = {prefix + name for name in names}
        results_dirs = tuple(sorted(directories))
        if not any((root / one).is_dir() for one in results_dirs):
            problems.append(f'no report at {results_dirs} — the slow classes of {source_file.relative_to(root)} cannot be seen')
            continue
        suites: dict[str, int] = {}
        for one in results_dirs:
            for name, skipped in reports[one].items():
                suites[name] = suites.get(name, 0) + skipped
        for name in sorted(expected):
            checked.append(name)
            if name not in suites:
                problems.append(f'{name} is tagged slow and did not run: no suite in {results_dirs}')
            elif suites[name]:
                problems.append(f'{name} is tagged slow and {suites[name]} of its tests were skipped')

    return problems, checked


@click.command()
@click.option('--quiet', is_flag=True)
@click.option(
    '--root',
    default=None,
    help='the tree to read (default: the repository this script lives in)',
)
@click.option("--since", type=float, default=None, help="Require a successful Gradle completion since this epoch time.")
@click.pass_context
def cli(ctx: click.Context, quiet: bool, root: str | None, since: float | None) -> None:
    tree = pathlib.Path(root).resolve() if root else ROOT
    try:
        mapping = source_reports(tree, since)
        problems, checked = find_problems(tree, mapping)
    except (OSError, RuntimeError) as exc:
        click.echo(f"ERROR: {exc}")
        raise ctx.exit(VALIDATION_FAILURE)

    for problem in problems:
        click.echo(f'ERROR: {problem}')

    unmapped = unmapped_slow_classes(tree, set(mapping))
    for entry in unmapped:
        click.echo(
            f'ERROR: {entry} is tagged slow and lives in a root the gate does not map — '
            f'it would run nowhere and be checked by nothing'
        )
    if unmapped:
        click.echo('')
        click.echo(
            'check-slow-tests-ran: a slow class in a root the gate does not map is a class '
            'nobody checks. Map the root (and make its test task run) or the rule is not the '
            'rule it says it is.'
        )
        raise ctx.exit(VALIDATION_FAILURE)

    if len(checked) < MIN_SLOW_CLASSES:
        click.echo(
            f'ERROR: the check found {len(checked)} slow class(es); fewer than '
            f'{MIN_SLOW_CLASSES} means it is not looking at the tree it thinks it is'
        )
        raise ctx.exit(VALIDATION_FAILURE)

    if problems:
        click.echo('')
        click.echo(
            'check-slow-tests-ran: a slow test that does not run is a test whose breakage '
            'nobody local ever sees — the suite is green locally and red in CI, and the two '
            'disagree about what the suite is.'
        )
        click.echo('  fix with — run the full suite (-Ptest.population=full) and make it pass')
        raise ctx.exit(VALIDATION_FAILURE)

    if not quiet:
        click.echo(
            f'check-slow-tests-ran: OK — {len(checked)} slow classes ran, none skipped'
        )
    raise ctx.exit(CLEAN)


if __name__ == '__main__':
    raise SystemExit(run(cli))
