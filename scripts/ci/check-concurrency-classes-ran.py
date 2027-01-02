#!/usr/bin/env python3
"""check-concurrency-classes-ran.py — every named test class really ran a test.

The name says which lane it was written for; the rule is the repository's one
rule for a lane that names its classes. The `concurrency` lane asks it about the
four classes that hold the database's write guarantee, and the `preview-storage`
lane asks it about the class that holds the preview image storage's guarantees.
Both ask the same question: did the class the lane names actually execute a test?

What went wrong
---------------
The `concurrency` job of `.github/workflows/ci.yml` runs four named classes and
holds the database's write guarantee. The build's own protection —
`failOnNoDiscoveredTests` — covers the *total* discovery of the selection, not
the discovery of each class the lane names. A selection of four classes of which
three exist still discovers tests, so the lane stayed green while one of the four
guarantees had quietly stopped being proved.

The first attempt at closing that compared the *class names* in the JUnit XML
against the four expected ones:

    grep -q "classname=\\"$class\\"" "$results"/*.xml

That is a weaker claim than it reads as. A report whose cases are all
`<skipped/>` names the class and satisfies the grep, so a class-level
`@Disabled`, an excluded method set, or a suite that ran zero tests all keep the
lane green. "The class is mentioned in the report" and "the class executed a
test" are different claims, and only the second one is the guarantee.

The rule
--------
Every expected class must appear in the reports the run produced **and** have at
least one test case that was not skipped. A missing report directory, an empty
report, a report belonging to another class, and a class whose every test was
skipped are all failures — "I could not see it" is never a pass.

`--quiet` suppresses the clean-run summary only, not diagnostics. A malformed
report is still named on stderr in quiet mode: the summary is what a passing run
owes nobody, while an unreadable report is evidence the reader has to know about
even when every expected class was proved beside it.

Usage:
    python3 scripts/ci/check-concurrency-classes-ran.py --results-dir shared/build/test-results/jvmTest --class a.b.C --class d.e.F
    python3 scripts/ci/check-concurrency-classes-ran.py --class a.b.C --quiet

Exit codes:
    0 — every named class ran at least one test
    1 — a class is absent, has no test case, or had every test skipped
    2 — the results directory could not be read: missing, not a directory, or not
        enumerable (a directory nobody can read yields an empty listing through
        `pathlib`, so it is asked about separately rather than read as "empty")
"""

from __future__ import annotations

import pathlib
import sys
import xml.etree.ElementTree as ET

import click

# This script must read reports the way the repository reads them everywhere
# else: `scripts/src/traceability/junit_xml.py` is the one JUnit reader, and a
# second reader would disagree with it about what a test case even is.
# Measured while writing the first version of this gate: it used
# `root.iter("testcase")`, which accepts a `testcase` nested under any wrapper,
# while the canonical reader accepts only direct children of a suite. The gate
# could therefore be green on a report the traceability pipeline reads as empty.
_SCRIPTS_SRC = str(pathlib.Path(__file__).resolve().parent.parent / 'src')
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)

from traceability.junit_xml import (  # noqa: E402
    TestCaseResult,
    iter_result_files,
    parse_junit_file_strict,
)


def executed_by_class(results_dir: pathlib.Path) -> dict[str, int]:
    """Class name -> how many of its test cases were not skipped.

    A case is read through the repository's own JUnit reader, and the reports are
    discovered by the same reader ([iter_result_files]) — the parse and the file
    set are one implementation, so this gate and the traceability pipeline cannot
    disagree about which documents hold test cases. The class of a case comes
    from `<testcase classname>`, never from `<testsuite name>`: Gradle appends
    the target suffix there (`TaskRepositoryAtomicWriteTest[jvm]`) and it matches
    no fully qualified name.
    """
    executed: dict[str, int] = {}
    # Both the parse and the discovery come from the one JUnit reader: a gate that
    # searched `**/*.xml` by itself would accept a nested report the traceability
    # pipeline never reads, and be green on evidence the rest of the repository
    # does not have.
    unreadable: list[pathlib.Path] = []
    for report in iter_result_files(results_dir):
        try:
            cases = parse_junit_file_strict(report)
        except (ET.ParseError, OSError):
            # * `ET.ParseError` — malformed XML;
            # * `OSError` — the file itself. `glob("*.xml")` also yields a
            #   *directory* whose name ends that way, and `ET.parse` raises
            #   `IsADirectoryError` on it, as it does on a permission error or a
            #   file that vanished between discovery and parsing.
            #
            # An unreadable report is missing evidence, not an empty result: it
            # contributes nothing, so the class it would have proved stays absent
            # and the gate reports it.
            unreadable.append(report)
            continue
        except LookupError as error:
            # An XML declaration naming an encoding Python does not have
            # (`encoding="bogus-encoding"`) escapes `ET.parse` as `LookupError`.
            # That *specific* failure is a report nobody can read; the rest of the
            # hierarchy is not. `IndexError` and `KeyError` inherit from
            # `LookupError`, and those are programming errors a report cannot
            # produce — reading one as "no evidence" is the failure this handler
            # exists to prevent, so they propagate.
            if isinstance(error, (KeyError, IndexError)):
                raise
            unreadable.append(report)
            continue
        for case in cases:
            if not isinstance(case, TestCaseResult) or not case.classname:
                continue
            if case.status == "skipped":
                executed.setdefault(case.classname, 0)
            else:
                executed[case.classname] = executed.get(case.classname, 0) + 1
    for report in unreadable:
        click.echo(f"warning: {report} could not be parsed as JUnit XML", err=True)
    return executed


def find_problems(results_dir: pathlib.Path, expected: list[str]) -> list[str]:
    """One message per class the run did not prove, in the order given."""
    if not results_dir.is_dir():
        return [
            f"no JUnit report at {results_dir} — none of "
            f"{', '.join(expected)} can be proved to have run"
        ]
    executed = executed_by_class(results_dir)
    problems: list[str] = []
    for classname in expected:
        ran = executed.get(classname)
        if ran is None:
            problems.append(f"{classname} has no test case in {results_dir} — it did not run")
        elif ran == 0:
            problems.append(
                f"{classname} ran, but every one of its test cases was skipped — "
                f"the guarantees it holds were not proved"
            )
    return problems


def unreadable_directory(results_dir: pathlib.Path) -> str | None:
    """Why the results directory cannot be enumerated, or `None` when it can.

    `pathlib` swallows a filesystem error while globbing — a directory without read
    permission yields an empty list rather than raising — so asking `is_dir()` is
    not the same question as asking whether the enumeration worked. Without this,
    a directory nobody can read reads as an empty directory, and the gate answers
    "the class did not run" where its own contract promises exit code 2.
    """
    try:
        next(iter(results_dir.iterdir()), None)
    except OSError as error:
        return f"{results_dir} cannot be read: {error}"
    return None


def check(results_dir: pathlib.Path, expected: list[str]) -> tuple[bool, list[str]]:
    """Whether the run proved every named class, and what it did not prove."""
    if not results_dir.exists():
        return False, find_problems(results_dir, expected)
    if not results_dir.is_dir():
        return False, [f"{results_dir} is not a directory"]
    unreadable = unreadable_directory(results_dir)
    if unreadable is not None:
        return False, [unreadable]
    problems = find_problems(results_dir, expected)
    return not problems, problems


@click.command()
@click.option("--quiet", is_flag=True, help="suppress the success summary; diagnostics are still printed")
@click.option(
    "--results-dir",
    default="shared/build/test-results/jvmTest",
    show_default=True,
    help="the JUnit report directory the run produced",
)
@click.option("--class", "classes", multiple=True, required=True, help="a class that must have run")
def cli(quiet: bool, results_dir: str, classes: tuple[str, ...]) -> None:
    directory = pathlib.Path(results_dir)
    expected = list(classes)
    if not directory.is_dir():
        click.echo(f"check-concurrency-classes-ran: {directory} is not a directory", err=True)
        raise SystemExit(2)
    unreadable = unreadable_directory(directory)
    if unreadable is not None:
        # The documented contract: a directory the gate cannot read is the tool
        # failing, not the run failing to prove something.
        click.echo(f"check-concurrency-classes-ran: {unreadable}", err=True)
        raise SystemExit(2)

    ok, problems = check(directory, expected)
    for problem in problems:
        click.echo(f"ERROR: {problem}")
    if problems:
        click.echo("")
        click.echo(
            "check-concurrency-classes-ran: a lane whose class did not execute proves "
            "nothing, and a red lane is the only thing that says so."
        )
        raise SystemExit(1)
    if not quiet:
        click.echo(f"check-concurrency-classes-ran: OK — {len(expected)} classes ran tests")


if __name__ == "__main__":
    cli()
