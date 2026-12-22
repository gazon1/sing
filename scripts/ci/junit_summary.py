#!/usr/bin/env python3
"""Print a compact JUnit XML summary for CI logs.

The summary is evidence for a human reading the step log: how many tests ran and
how many failed. It reads JUnit XML reports produced by a preceding command and
never changes that command's exit code.
"""

from __future__ import annotations

import argparse
import glob
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


def summarize(paths: list[str]) -> dict[str, int]:
    roots = [ET.parse(path).getroot() for path in paths]
    tests = sum(int(root.get("tests", "0")) for root in roots)
    failures = sum(
        int(root.get("failures", "0")) + int(root.get("errors", "0")) for root in roots
    )
    return {"files": len(roots), "tests": tests, "failures": failures}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--glob", required=True, dest="pattern", help="Glob for JUnit XML files.")
    parser.add_argument("--label", default="tests", help="Label printed in the summary.")
    args = parser.parse_args(argv)

    paths = sorted(glob.glob(args.pattern))
    summary = summarize(paths)
    print(f"{args.label}: {summary['tests']} failures: {summary['failures']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
