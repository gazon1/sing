#!/usr/bin/env python3
"""check-maestro-shard.py — the verdict of one E2E shard.

The CI gate (`scripts/ci/check-maestro-results.py`) measures a whole run: it
holds the run to the floor and to the cause registry. This script holds one
shard to the same registry, and it is what decides whether the shard's job is
green.

The rule is the registry's own:

* a failure whose cause the registry lists as accepted is debt the
  repository has agreed to carry — the shard is green, and the debt is named
  in the log and counted against the floor by the whole-run gate;
* a failure whose cause the registry has never heard of is the debt changing
  kind, and the shard is red: nothing has agreed to carry it;
* a failure whose cause the registry marks as *fixed* is a regression, and the
  shard is red;
* an app that crashed or ANR'd underneath the flows is red whatever the flows
  said — a run that crashed did not test what it says it tested.

The facts come from the runner (`scripts/run-maestro-e2e.py`): its exit code
and the crashes its logcat collector saw. The reports come from the runner
too, and the registry from `config/docs/maestro-debt.yaml`.

Usage:
    python3 scripts/ci/check-maestro-shard.py [--results-dir DIR]
        [--facts FILE] [--debt FILE]

Exit codes:
    0 — every failure in this shard is a cause the registry accepts, and the
        app did not crash
    1 — a failure on a cause the registry does not accept, a crash, or a
        shard that did not run
    2 — the results directory, the facts or the registry could not be read
"""
from __future__ import annotations

import argparse
import json
import pathlib
import sys
from dataclasses import dataclass, field

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
_SRC = pathlib.Path(__file__).resolve().parent.parent / "src"
if str(_SRC) not in sys.path:
    sys.path.insert(0, str(_SRC))

from emulator.maestro._debt import (  # noqa: E402
    Registry,
    Verdict,
    cause_key,
    judge_causes,
    read_registry,
)
from emulator.maestro._reports import read_reports  # noqa: E402

CLEAN = 0
VALIDATION_FAILURE = 1
IO_ERROR = 2

#: The runner's exit code for a device that never came up.
EXIT_DEVICE_UNAVAILABLE = 3

DEFAULT_RESULTS = ROOT / "build" / "maestro-results"
DEFAULT_DEBT = ROOT / "config" / "docs" / "maestro-debt.yaml"
FACTS_FILENAME = "shard-facts.json"


@dataclass
class ShardVerdict:
    """What one shard's failures mean to the repository."""

    failures: list[tuple[str, str]] = field(default_factory=list)
    #: cause key -> the flows that failed on it
    causes: dict[str, list[str]] = field(default_factory=dict)
    verdict: Verdict | None = None
    crashes: list[str] = field(default_factory=list)
    findings: list[str] = field(default_factory=list)

    @property
    def failed(self) -> bool:
        """Whether this shard is red."""
        return bool(self.findings)


def read_facts(path: pathlib.Path) -> tuple[int | None, list[str], list[str]]:
    """The runner's facts: its exit code, the crashes, and what is missing.

    A missing facts file is not a crash and not a pass: it means the runner
    did not finish, so the shard did not run, and a shard that did not run is
    red.
    """
    if not path.is_file():
        return None, [], [f"{path.name} is missing — the runner did not finish, so this shard did not run"]
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        return None, [], [f"{path.name} could not be read ({exc})"]
    if not isinstance(raw, dict):
        return None, [], [f"{path.name} does not describe a run"]
    exit_code = raw.get("exit_code")
    crashes = raw.get("crashes")
    return (
        int(exit_code) if isinstance(exit_code, int) else None,
        [str(line) for line in crashes] if isinstance(crashes, list) else [],
        [],
    )


def judge_shard(
    results_dir: pathlib.Path,
    registry: Registry,
    exit_code: int | None,
    crashes: list[str],
) -> ShardVerdict:
    """Judge one shard's reports against the registry."""
    shard = ShardVerdict(crashes=list(crashes))

    if exit_code is None:
        shard.findings.append("the runner did not say how the shard ended")
    elif exit_code == EXIT_DEVICE_UNAVAILABLE:
        shard.findings.append(
            f"the device never came up (the runner's exit code was {exit_code}) — "
            f"the shard did not test anything"
        )

    if crashes:
        shard.findings.append(
            f"the app crashed or ANR'd during the shard ({len(crashes)} line(s)) — "
            f"a run that crashed did not test what it says it tested"
        )

    reports, unreadable = read_reports(results_dir)
    for name, why in unreadable:
        shard.findings.append(f"{name}: {why} — the shard's result is incomplete")
    if not reports:
        shard.findings.append(
            f"{results_dir} holds no report — the shard produced no result at all"
        )
        return shard

    for report in reports:
        if not report.failed:
            continue
        flow = report.flow or report.name
        message = report.messages[0]
        shard.failures.append((flow, message))
        shard.causes.setdefault(cause_key(message), []).append(flow)

    verdict = judge_causes(shard.causes, registry)
    shard.verdict = verdict
    for key in verdict.unknown:
        shard.findings.append(
            f"'{key}' — {len(shard.causes[key])} flow(s) failed on a cause the "
            f"registry at {registry.path} does not list; a new cause is the debt "
            f"changing kind, and nothing has agreed to carry it"
        )
    for key in verdict.regressed:
        cause = registry.causes.get(key)
        shard.findings.append(
            f"'{key}' — {len(shard.causes[key])} flow(s) failed on a cause the "
            f"registry marks as fixed"
            + (f" (issue #{cause.issue})" if cause and cause.issue else "")
            + "; that is a regression, not new debt"
        )
    return shard


def format_verdict(shard: ShardVerdict) -> str:
    """The shard's verdict, in the words a reader needs."""
    lines = ["maestro shard verdict"]
    if shard.causes:
        lines.append(f"  failures: {len(shard.failures)}")
        for key in sorted(shard.causes):
            flows = ", ".join(shard.causes[key])
            lines.append(f"    {len(shard.causes[key])}  {key}  ({flows})")
    else:
        lines.append("  failures: 0")
    if shard.verdict is not None:
        for key in shard.verdict.tolerated:
            lines.append(f"  tolerated (debt the repository accepts): {key}")
    for finding in shard.findings:
        lines.append(f"  finding: {finding}")
    if not shard.findings:
        lines.append("  the shard is green: every failure is a cause the registry accepts")
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--results-dir",
        type=pathlib.Path,
        default=DEFAULT_RESULTS,
        help="the directory the runner wrote the shard's reports to",
    )
    parser.add_argument(
        "--facts",
        type=pathlib.Path,
        default=None,
        help="the runner's facts file (default: <results-dir>/%s)" % FACTS_FILENAME,
    )
    parser.add_argument(
        "--debt",
        type=pathlib.Path,
        default=DEFAULT_DEBT,
        help="the cause registry",
    )
    args = parser.parse_args(argv)

    facts_path = args.facts or (args.results_dir / FACTS_FILENAME)

    try:
        registry = read_registry(args.debt)
    except (OSError, ValueError) as exc:
        print(f"the cause registry could not be read: {exc}", file=sys.stderr)
        return IO_ERROR

    exit_code, crashes, missing = read_facts(facts_path)
    shard = judge_shard(args.results_dir, registry, exit_code, crashes)
    shard.findings.extend(missing)

    print(format_verdict(shard))
    if shard.failed:
        return VALIDATION_FAILURE
    return CLEAN


if __name__ == "__main__":
    sys.exit(main())
