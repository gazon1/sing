#!/usr/bin/env python3
"""check-instrumented-class.py — one class of the device tier, held to a verdict.

## The defect this catches

The instrumented tier runs on a pull request as an *advisory* smoke: one class,
`AppStartupTest`, whose failure does not block a merge (ADR
`2026-10-20-android-instrumented-smoke-on-every-pr.md`). That is the right
default for the question the smoke answers — "does the app still start on a
device?" — because a device is the flakiest part of any Android CI, and a
flaky device must not hold a merge hostage.

It is the wrong default for a question that is not about the device. The app's
words are read through the platform on Android: the strings live in the app's
assets and the language is the one the resource environment names. A desktop
test reads the same bundle through a different reader, so it cannot say what
the phone resolves — and a phone that resolves the bundle in the wrong
language is a defect in the app, not a flake in the machine.

So the locale class runs next to the smoke, in the same emulator session, and
this script is what gives it a verdict: a class that ran and failed is a
failure of the pull request.

## What this gate holds

The class named by `--class`:

- **ran and every test passed** — the check passed;
- **ran and at least one test failed, errored or was skipped** — the check
  failed, and the failing test names are printed;
- **did not run, although the instrumentation itself succeeded** — the check
  failed. The run said it was green and the class is not in its report: a
  broken class filter, a class that was renamed, a report that was not written
  where it is read — every one of them is a check that did not happen, and a
  check that did not happen is not a check that passed;
- **did not run, and the device did not finish the run** — the check is
  *inconclusive*. The emulator died, the run was cancelled: the machine said
  nothing about the app, and the machine is not the app. This is a warning,
  and it is a warning of its own kind — it is not a pass, and it is not a
  failure of the pull request either;
- **did not run, and the run never happened at all** — the check failed. There
  is no device failure to blame here: the run did not start, so the gate did
  not run, and a gate that did not run is not a gate that passed.

The two answers are kept apart on purpose. A red X that means "nothing
happened" reads like "the app is broken", and a green X that means "nothing
happened" is worse: it says the app is fine when nothing was checked.

## How it knows what the run did

The report alone cannot say whether a missing class means "the run was green
and the class is gone" or "the run died before the class" — the report of a
run that died early looks like the report of a run that never had the class in
it. So the caller passes what it knows about the run in `--run-outcome`, and
the verdict is the two facts read together.

## Where it runs

After the emulator run, in `.github/workflows/android-device-tests.yml` — the
same place the floor is checked, because both of them read the report the run
leaves on disk.

Usage: python3 scripts/check-instrumented-class.py --class <fqn>
                                                      [--run-outcome <outcome>]
                                                      [--report-dir DIR]
                                                      [--json] [--quiet]

Exit codes:
  0 — the class ran and every test in it passed
  1 — the class ran with a failed, errored or skipped test, or the class did
      not run and no device failure explains it (the run succeeded, or it never
      happened)
  2 — the class did not run and the device did not finish the run: inconclusive
"""

from __future__ import annotations

import json
import pathlib
import sys
import xml.etree.ElementTree as ET

import click

# This script must resolve `sgate` against *this* checkout: an editable
# install of a sibling worktree is a different tree under the same name.
_SCRIPTS_SRC = str(pathlib.Path(__file__).resolve().parent / "src")
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)

from sgate.commands.base import run  # noqa: E402

CLEAN = 0
VALIDATION_FAILURE = 1
INCONCLUSIVE = 2

# What the caller knows about the run that produced the report. Everything
# except a run that completed is a run that did not reach the class.
RUN_OUTCOMES = ("success", "failed", "cancelled", "not_run", "unknown")

ROOT = pathlib.Path(__file__).resolve().parent.parent
REPORT_DIR = ROOT / "androidApp" / "build" / "outputs" / "androidTest-results" / "connected"


def report_files(report_dir: pathlib.Path) -> list[pathlib.Path]:
    """The JUnit XML files of the instrumented run."""
    if not report_dir.is_dir():
        return []
    return sorted(p for p in report_dir.rglob("*.xml") if p.is_file())


def class_outcome(report_dir: pathlib.Path, class_name: str) -> dict:
    """What one class of the run did: the tests it ran, and the ones that failed."""
    tests = 0
    failures: list[str] = []
    skipped: list[str] = []
    for path in report_files(report_dir):
        try:
            tree = ET.parse(path)  # noqa: S314 — the report is written by AGP, not by a user
        except (ET.ParseError, OSError):
            continue
        for case in tree.getroot().iter("testcase"):
            name = case.get("classname") or case.get("class") or "unknown"
            if name != class_name:
                continue
            tests += 1
            label = f"{name}.{case.get('name')}"
            if case.find("failure") is not None or case.find("error") is not None:
                failures.append(label)
            if case.find("skipped") is not None:
                skipped.append(label)
    return {
        "class": class_name,
        "tests": tests,
        "failures": failures,
        "skipped": skipped,
        "ran": tests > 0,
        "reports": len(report_files(report_dir)),
    }


def verdict_of(outcome: dict, run_outcome: str) -> tuple[str, list[str]]:
    """The verdict on the class, and the findings that produced it.

    The verdict is one of three words, and they are not interchangeable:
    `passed` says the class ran and was green, `failed` says the class is a
    problem, and `inconclusive` says the machine never got to answer.
    """
    if outcome["ran"]:
        findings = [f"{name} failed" for name in outcome["failures"]]
        findings += [f"{name} was skipped" for name in outcome["skipped"]]
        return ("failed" if findings else "passed"), findings

    if run_outcome in ("failed", "cancelled"):
        # The device did not finish the run: it says nothing about the app.
        return "inconclusive", [
            f"{outcome['class']} did not run — the device did not finish the run ({run_outcome}); "
            "the check did not answer"
        ]

    if run_outcome == "success":
        # The run said it was green and the class is not in the report. A check
        # that did not happen is not a check that passed.
        return "failed", [
            f"{outcome['class']} did not run in a successful instrumentation run; the check did not answer"
        ]

    # The run never happened: there is no device failure to blame, and a gate
    # that did not run is not a gate that passed.
    return "failed", [
        f"{outcome['class']} did not run — the instrumentation run did not happen ({run_outcome}); "
        "the check did not answer"
    ]


@click.group()
def cli() -> None:
    """Hold one class of the instrumented run to a verdict."""


@cli.command()
@click.option(
    "--class", "class_name", required=True, help="The fully-qualified class to hold to a verdict."
)
@click.option(
    "--run-outcome",
    type=click.Choice(RUN_OUTCOMES),
    default="unknown",
    help="What the caller knows about the run that produced the report.",
)
@click.option(
    "--report-dir",
    type=click.Path(path_type=pathlib.Path),
    default=REPORT_DIR,
    help="Where the run's JUnit XML files are.",
)
@click.option("--json", "as_json", is_flag=True, help="Print the outcome as JSON.")
@click.option("--quiet", is_flag=True, help="Print only the findings.")
@click.pass_context
def check(
    ctx: click.Context,
    class_name: str,
    run_outcome: str,
    report_dir: pathlib.Path,
    as_json: bool,
    quiet: bool,
) -> None:
    """The verdict on one class of the device run."""
    outcome = class_outcome(report_dir, class_name)
    verdict, findings = verdict_of(outcome, run_outcome)
    if as_json:
        click.echo(
            json.dumps(
                {**outcome, "run_outcome": run_outcome, "verdict": verdict, "findings": findings},
                ensure_ascii=False,
                indent=2,
            )
        )
    elif not quiet:
        if verdict == "inconclusive":
            click.echo(
                f"instrumented class: {class_name} did not run — the device did not finish the run "
                f"({run_outcome}); the check did not answer"
            )
        elif outcome["ran"]:
            click.echo(
                f"instrumented class: {class_name} — {outcome['tests']} tests, "
                f"{len(outcome['failures'])} failed, {len(outcome['skipped'])} skipped"
            )
        else:
            click.echo(f"instrumented class: {class_name} did not run — the check did not answer")
    for finding in findings:
        click.echo(f"instrumented class: {finding}")
    if verdict == "passed":
        raise ctx.exit(CLEAN)
    if verdict == "failed":
        raise ctx.exit(VALIDATION_FAILURE)
    raise ctx.exit(INCONCLUSIVE)


def main(argv: list[str] | None = None) -> int:
    return run(cli.main, argv)


if __name__ == "__main__":
    sys.exit(main())
