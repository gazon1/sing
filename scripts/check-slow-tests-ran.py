#!/usr/bin/env python3
"""check-slow-tests-ran.py — every `@Tag("slow")` class ran in the full suite.

Usage:
    ./gw writeTestTaskModel
    python3 scripts/check-slow-tests-ran.py
    python3 scripts/check-slow-tests-ran.py --quiet
    python3 scripts/check-slow-tests-ran.py --since "$RUN_STARTED"
    python3 scripts/check-slow-tests-ran.py --lane merge
"""

from __future__ import annotations

import os
import pathlib
import re
import sys

import click

_SCRIPTS_SRC = str(pathlib.Path(__file__).resolve().parent / 'src')
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)
_SCRIPTS_DIR = str(pathlib.Path(__file__).resolve().parent)
if _SCRIPTS_DIR not in sys.path:
    sys.path.insert(0, _SCRIPTS_DIR)

import arch_suite  # noqa: PLC0415
import workflow_gradle as wg  # noqa: PLC0415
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

SOURCES = (
    ('shared/src/commonTest/kotlin', 'shared/build/test-results/jvmTest'),
    ('shared/src/jvmTest/kotlin', ('shared/build/test-results/jvmTest', arch_suite.report_dir())),
    ('shared/src/androidHostTest/kotlin', 'shared/build/test-results/testAndroidHostTest'),
    ('desktopApp/src/jvmTest/kotlin', 'desktopApp/build/test-results/test'),
    ('mcp-server/src/test/kotlin', 'mcp-server/build/test-results/test'),
    ('detekt-rules/src/test/kotlin', 'detekt-rules/build/test-results/test'),
    ('adr-cli/src/test/kotlin', 'adr-cli/build/test-results/test'),
    ('adr-core/src/jvmTest/kotlin', 'adr-core/build/test-results/jvmTest'),
)
MERGE_SOURCES = (
    ('integration-tests/src/test/kotlin', 'integration-tests/build/test-results/test'),
)
LANES = {'ordinary': SOURCES, 'merge': MERGE_SOURCES}


def sources_of(lane: str):
    return LANES[lane]


def source_reports(root: pathlib.Path, since: float | None = None) -> dict[str, tuple[str, ...]]:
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


MIN_SLOW_CLASSES = {'ordinary': 10, 'merge': 1}


def _scanner():
    scripts_dir = str(pathlib.Path(__file__).resolve().parent)
    added = scripts_dir not in sys.path
    if added:
        sys.path.insert(0, scripts_dir)
    try:
        import scanning  # noqa: PLC0415
    finally:
        if added:
            sys.path.remove(scripts_dir)
    return scanning


SLOW_TAG = "slow"


def is_slow(tags: list[str]) -> bool:
    return SLOW_TAG in tags


def slow_classes(source_root: pathlib.Path) -> set[str]:
    if not source_root.is_dir():
        return set()
    scanner = _scanner()
    names: set[str] = set()
    for source_file in sorted(source_root.rglob('*Test.kt')):
        source = source_file.read_text(encoding='utf-8', errors='replace')
        package = re.search(r"(?m)^\s*package\s+([\w.]+)", strip_code(source))
        prefix = f"{package.group(1)}." if package else ""
        for name in scanner.test_classes_in(source):
            if is_slow(scanner.read_tags(source, name)):
                names.add(prefix + name)
    return names


def reported_suites(results_dir: pathlib.Path) -> dict[str, int]:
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
    roots: list[pathlib.Path] = []
    for dirpath, dirnames, filenames in os.walk(tree):
        dirnames[:] = [d for d in dirnames if d not in ('build', '.gradle', '.git')]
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
                roots.append(kotlin)
    return roots


def unmapped_slow_classes(root: pathlib.Path, mapped: set[str]) -> list[str]:
    scanner = _scanner()
    unmapped: list[str] = []
    for source_root in test_roots(root):
        try:
            relative = str(source_root.relative_to(root))
        except ValueError:
            continue
        if relative in mapped:
            continue
        for source_file in sorted(source_root.rglob('*Test.kt')):
            source = source_file.read_text(encoding='utf-8', errors='replace')
            for name in scanner.test_classes_in(source):
                if is_slow(scanner.read_tags(source, name)):
                    unmapped.append(f'{relative}:{name}')
    return sorted(unmapped)


def find_problems(root: pathlib.Path, lane_or_mapping='ordinary', since: float | None = None) -> tuple[list[str], list[str]]:
    problems: list[str] = []
    checked: list[str] = []

    if isinstance(lane_or_mapping, str):
        lane = lane_or_mapping
        for source_rel, results_rel in sources_of(lane):
            source_root = root / source_rel
            results_dirs = results_rel if isinstance(results_rel, tuple) else (results_rel,)
            expected = slow_classes(source_root)
            if not expected:
                continue
            if not any((root / one).is_dir() for one in results_dirs):
                problems.append(
                    f'no report at {results_rel} — the slow classes of {source_rel} '
                    f'({", ".join(sorted(expected))}) cannot be seen'
                )
                continue
            suites: dict[str, int] = {}
            for one in results_dirs:
                for name, skipped in reported_suites(root / one).items():
                    suites[name] = suites.get(name, 0) + skipped
            for name in sorted(expected):
                checked.append(name)
                if name not in suites:
                    problems.append(f'{name} is tagged slow and did not run: no suite in {results_rel}')
                elif suites[name]:
                    problems.append(f'{name} is tagged slow and {suites[name]} of its tests were skipped')
        return problems, checked

    mapping = lane_or_mapping
    if mapping is None:
        mapping = source_reports(root, since)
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
@click.option(
    '--lane',
    type=click.Choice(sorted(LANES)),
    default=None,
    help=(
        'the lane whose reports are checked: `ordinary` (the full JVM run) or '
        '`merge` (the migration suite, which runs at the merge of dev into main)'
    ),
)
@click.option('--since', type=float, default=None, help="Require a successful Gradle completion since this epoch time.")
@click.pass_context
def cli(ctx: click.Context, quiet: bool, root: str | None, lane: str | None, since: float | None) -> None:
    tree = pathlib.Path(root).resolve() if root else ROOT
    try:
        if lane is not None:
            problems, checked = find_problems(tree, lane)
            mapped = {source for source, _ in SOURCES} | {source for source, _ in MERGE_SOURCES}
            unmapped = unmapped_slow_classes(tree, mapped)
            floor = MIN_SLOW_CLASSES[lane]
        elif since is not None:
            mapping = source_reports(tree, since)
            problems, checked = find_problems(tree, mapping)
            unmapped = unmapped_slow_classes(tree, set(mapping))
            floor = 10
        else:
            mapping = source_reports(tree)
            problems, checked = find_problems(tree, mapping)
            unmapped = unmapped_slow_classes(tree, set(mapping))
            floor = 10
    except (OSError, RuntimeError) as exc:
        click.echo(f"ERROR: {exc}")
        raise ctx.exit(VALIDATION_FAILURE)

    for problem in problems:
        click.echo(f'ERROR: {problem}')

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

    if len(checked) < floor:
        click.echo(
            f'ERROR: the check found {len(checked)} slow class(es); fewer than '
            f'{floor} means it is not looking at the tree it thinks it is'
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
