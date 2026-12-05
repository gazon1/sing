#!/usr/bin/env python3
"""fetch-ci-failures.py — the failures of a CI run, read from its artifacts.

Why
---
A failing Gradle test task in CI says only "See the report at: <workspace
path>". That path lives on the runner, so without this helper the only way to
learn why a build went red is to reproduce it locally.

So this script downloads the run's artifacts and reads the JUnit XML in them.

The XML is read by ``scripts/src/traceability/junit_xml.py`` — the
repository's one JUnit reader. The Bash version of this script carried its own
inline parser inside a Python heredoc, and two readers are two answers: the
inline one counted failures from the `<testsuite>` attributes and gave an
`<error>` a different meaning than the shared reader does. One parse, one
answer.

Usage
-----
    scripts/fetch-ci-failures.py [run-id] [--keep] [--depth N]

    run-id   CI run id (default: the latest CI run on the current branch)
    --keep   do not delete the extracted artifact directory
    --depth  stack frames to print per failure (default 8)

Exit codes:
    0  no failing tests found
    1  at least one failing test (the summary is still printed)
    2  usage / tooling error
"""

from __future__ import annotations

import argparse
import pathlib
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from dataclasses import dataclass, field

# `scripts/src` on sys.path, and it has to be there *before* the first import
# that uses it: this script must read the reader from *this* checkout, not from
# whatever happens to be installed. When this file is loaded by a test harness
# via importlib, sys.path[0] is `scripts/tests` and the package is invisible;
# this file's own location is authoritative.
_scripts_src = str(pathlib.Path(__file__).resolve().parent / "src")
if _scripts_src not in sys.path:
    sys.path.insert(0, _scripts_src)

from traceability.junit_xml import (  # noqa: E402
    TestCaseResult,
    parse_junit_file_strict,
)

#: The width of the rule that separates one failure block from the next.
SEPARATOR_WIDTH = 72

#: How many stack frames one failure prints unless `--depth` says otherwise.
DEFAULT_DEPTH = 8


@dataclass(frozen=True)
class Failure:
    """One failing test, as the shared reader saw it.

    `message` is the failure element's `message` attribute and `stacktrace`
    is its body — Gradle puts the exception's `toString()` in the attribute and
    the frames in the body, so a reporter that reads only one of them prints a
    summary where the evidence is.
    """

    classname: str
    name: str
    message: str
    stacktrace: str
    flaky_attempts: int = 0


@dataclass(frozen=True)
class Report:
    """What the downloaded reports say.

    `total` and `skipped` are counted from the parsed testcases, not from
    the `<testsuite>` attributes: the attributes are a summary the writer
    computed, and the testcases are the evidence.
    """

    failures: list[Failure] = field(default_factory=list)
    total: int = 0
    skipped: int = 0
    problems: list[str] = field(default_factory=list)


def _failure_of(case: TestCaseResult) -> Failure:
    """One failing case as a `Failure`.

    @param case: the parsed testcase.
    @return: the failure, with the class and name the reader found.
    """
    return Failure(
        classname=case.classname or "?",
        name=case.name or "?",
        message=case.message,
        stacktrace=case.stacktrace,
        flaky_attempts=case.flaky_attempts,
    )


def read_reports(paths: list[pathlib.Path]) -> Report:
    """The failures, the counts and the unreadable files among `paths`.

    Every file is read by the shared reader. A file it cannot parse is
    recorded as a problem and the rest are still read: one corrupt report must
    not cost the reader every other report in the run.
    """
    failures: list[Failure] = []
    problems: list[str] = []
    total = 0
    skipped = 0
    for path in paths:
        try:
            results = parse_junit_file_strict(path)
        except ET.ParseError as exc:
            problems.append(f"{path}: parse error {exc}")
            continue
        except OSError as exc:
            problems.append(f"{path}: could not be read ({exc})")
            continue
        for case in results:
            total += 1
            if case.status == "skipped":
                skipped += 1
            if case.failed_like:
                failures.append(_failure_of(case))
    return Report(failures=failures, total=total, skipped=skipped, problems=problems)


def stack_frames(stacktrace: str, depth: int) -> list[str]:
    """The stack lines of a failure, at most `depth` of them.

    Blank lines are dropped: a trace with gaps in it is still a trace, and an
    empty line is not a frame.
    """
    lines = [line.rstrip() for line in stacktrace.splitlines() if line.strip()]
    return lines[:depth]


def failure_lines(failure: Failure, depth: int) -> list[str]:
    """One failure as the lines of its block.

    The message comes first because it is the sentence a reader wants; the
    frames follow, limited to `depth`. A frame that repeats the message
    verbatim is dropped — the message is already above it.
    """
    lines = [f"{failure.classname}.{failure.name}"]
    if failure.message:
        lines.append(f"    {failure.message}")
    frames = stack_frames(failure.stacktrace, depth + 1)
    if failure.message and frames and frames[0].strip() == failure.message.strip():
        frames = frames[1:]
    lines.extend(f"    {frame}" for frame in frames[:depth])
    if not failure.message and not frames:
        lines.append("    <no message>")
    if failure.flaky_attempts:
        lines.append(
            f"    (also failed {failure.flaky_attempts} earlier attempt(s) "
            "before the terminal failure)"
        )
    return lines


def render(report: Report, depth: int) -> list[str]:
    """The report as text: one block per failure, then the summary.

    A report without failures says so in one line instead of printing an empty
    summary — "no failing tests" is an answer, and an empty block is not.
    """
    if not report.failures:
        return [f"no failing tests — {report.total} tests, {report.skipped} skipped"]
    lines: list[str] = []
    for failure in report.failures:
        lines.append("=" * SEPARATOR_WIDTH)
        lines.extend(failure_lines(failure, depth))
    lines.append("=" * SEPARATOR_WIDTH)
    lines.append(
        f"summary: {len(report.failures)} failing / {report.total} tests "
        f"({report.skipped} skipped)"
    )
    return lines


def exit_code_for(report: Report) -> int:
    """The exit code the run of the script deserves.

    1 when a test failed, 2 when a report could not be read — an unreadable
    report is incomplete evidence, and "no failing tests" cannot be claimed
    over it — and 0 otherwise.
    """
    if report.failures:
        return 1
    if report.problems:
        return 2
    return 0


def find_junit_xml(dest: pathlib.Path) -> list[pathlib.Path]:
    """The JUnit XML among the extracted artifacts.

    The files of a Gradle test task live under `build/test-results`, which is
    the shape the CI workflow uploads; they are found by their directory as
    well as by the `TEST-*.xml` name, because a name is a convention and a
    directory is where the reports of a task are.
    """
    found: set[pathlib.Path] = set(dest.rglob("TEST-*.xml"))
    for directory in dest.rglob("test-results"):
        if directory.is_dir():
            found.update(directory.rglob("*.xml"))
    return sorted(found)


def find_html_reports(dest: pathlib.Path) -> list[pathlib.Path]:
    """The task-level HTML report index of every test task in the artifacts.

    A Gradle HTML report has an `index.html` per test class under the
    task's own directory; pointing at those would bury the one link a reader
    wants under hundreds of paths. So the task-level index is the one that is
    reported: `reports/tests/<task>/index.html`.
    """
    found = []
    for path in dest.rglob("index.html"):
        if path.parent.parent.name == "tests" and path.parent.parent.parent.name == "reports":
            found.append(path)
    return sorted(found)


def latest_run_id() -> str:
    """The id of the latest CI run on the current branch, or an empty string.

    @return: the run id, or `""` when it cannot be resolved.
    """
    result = subprocess.run(
        [
            "gh",
            "run",
            "list",
            "--workflow",
            "CI",
            "--limit",
            "1",
            "--json",
            "databaseId",
            "--jq",
            ".[0].databaseId",
        ],
        capture_output=True,
        text=True,
        check=False,
    )
    return result.stdout.strip()


def gh_authenticated() -> bool:
    """Whether `gh` is installed and authenticated."""
    if shutil.which("gh") is None:
        return False
    result = subprocess.run(
        ["gh", "auth", "status"], capture_output=True, text=True, check=False
    )
    return result.returncode == 0


def download_artifacts(run_id: str, dest: pathlib.Path) -> bool:
    """Download the artifacts of a run into `dest`.

    @param run_id: the CI run id.
    @param dest: the directory the artifacts land in.
    @return: whether the download succeeded.
    """
    result = subprocess.run(
        ["gh", "run", "download", run_id, "--dir", str(dest)],
        capture_output=True,
        text=True,
        check=False,
    )
    return result.returncode == 0


def depth_value(text: str) -> int:
    """Parse the `--depth` argument.

    @param text: the argument as written.
    @return: the number of stack frames to print.
    @raises argparse.ArgumentTypeError: when the argument is not a
        non-negative number.
    """
    try:
        value = int(text)
    except ValueError:
        raise argparse.ArgumentTypeError("--depth needs a number") from None
    if value < 0:
        raise argparse.ArgumentTypeError("--depth needs a non-negative number")
    return value


def parse_args(argv: list[str]) -> argparse.Namespace:
    """Parse the command line.

    @param argv: the arguments, without the program name.
    @return: the parsed arguments.
    """
    parser = argparse.ArgumentParser(
        prog="fetch-ci-failures.py",
        description=(
            "Download a CI run's test artifacts and print a compact failure summary."
        ),
    )
    parser.add_argument(
        "run_id",
        nargs="?",
        default=None,
        help="CI run id (default: the latest CI run on the current branch)",
    )
    parser.add_argument(
        "--keep",
        action="store_true",
        help="do not delete the extracted artifact directory",
    )
    parser.add_argument(
        "--depth",
        type=depth_value,
        default=DEFAULT_DEPTH,
        help=f"stack frames to print per failure (default {DEFAULT_DEPTH})",
    )
    return parser.parse_args(argv)


def main(argv: list[str]) -> int:
    """Download a run's artifacts and print its failures.

    @param argv: the arguments, without the program name.
    @return: 0 when no test failed, 1 when one did, 2 on a usage or tooling
        error.
    """
    args = parse_args(argv)

    if shutil.which("gh") is None:
        print("gh is required", file=sys.stderr)
        return 2
    if not gh_authenticated():
        print("gh is not authenticated", file=sys.stderr)
        return 2

    run_id = args.run_id
    if run_id is None:
        run_id = latest_run_id()
        if not run_id:
            print("could not resolve a run id; pass one explicitly", file=sys.stderr)
            return 2
        print(f"latest CI run: {run_id}")

    dest = pathlib.Path(tempfile.mkdtemp(prefix=f"ci-failures-{run_id}-"))
    try:
        print(f"downloading artifacts of run {run_id} into {dest} ...")
        if not download_artifacts(run_id, dest):
            print(f"run {run_id} has no downloadable artifacts.", file=sys.stderr)
            print(
                "HTML and JUnit reports are only uploaded for runs that include the",
                file=sys.stderr,
            )
            print(
                "test-report upload steps in .github/workflows/ci.yml.", file=sys.stderr
            )
            return 2

        html_reports = find_html_reports(dest)
        if html_reports:
            print()
            print("HTML reports:")
            for path in html_reports:
                print(f"  {path}")
        print()

        xml_paths = find_junit_xml(dest)
        if not xml_paths:
            print("no JUnit XML found in the downloaded artifacts")
            if not args.keep:
                print("extracted files removed; re-run with --keep to inspect them")
            return 0

        report = read_reports(xml_paths)
        for problem in report.problems:
            print(problem, file=sys.stderr)

        if report.failures:
            for line in render(report, args.depth):
                print(line)
        elif report.problems:
            print(
                f"could not read {len(report.problems)} report(s) — "
                "the failure set is incomplete"
            )
        else:
            for line in render(report, args.depth):
                print(line)

        if not args.keep:
            print("extracted files removed; re-run with --keep to inspect them")
        return exit_code_for(report)
    finally:
        if not args.keep:
            shutil.rmtree(dest, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
