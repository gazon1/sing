#!/usr/bin/env python3
"""Merges the reports of several runs of the generator benchmark (#3449).

Every report is a list of key=value lines. The merged report keeps, for each
key, the value the **kind** of the key asks for:

- a **time** (`phase.*.minMs`, `lib.*`) — the **minimum** of the runs: the
  fastest run is the one least disturbed by the machine;
- a **memory** (`heap.*`, `rss.*`) — the **maximum** of the runs: the peak is
  what the generator costs, and the run that happened to be disturbed is the
  one that shows the real ceiling;
- everything else (the seed, the resolved parameters, the counts, the sizes,
  the versions) — the value the runs **agree** on: those are properties of the
  configuration, and a run that reports another one is a different
  configuration, not a better measurement. A disagreement fails the merge
  instead of being resolved silently.

Mixing the two rules — taking the minimum of a peak — understates memory by
the very spread the runs were made to expose: a generator that reached 2.4 GB
in one of three runs must not be reported as a 1.9 GB generator.

    scripts/merge-bench-reports.py run1.txt run2.txt run3.txt > merged.txt
"""

import sys
from typing import Iterable


def _kind(key: str) -> str:
    """The aggregation rule a key asks for."""
    if key.startswith("phase.") or key.startswith("lib."):
        return "time"
    if key.startswith("heap.") or key.startswith("rss."):
        return "memory"
    return "same"


def _read(path: str) -> list[tuple[str, str]]:
    pairs: list[tuple[str, str]] = []
    with open(path, encoding="utf-8") as handle:
        for line in handle:
            line = line.rstrip("\n")
            if "=" not in line:
                continue
            key, _, value = line.partition("=")
            pairs.append((key, value))
    return pairs


def merge(paths: Iterable[str]) -> tuple[list[tuple[str, str]], list[str]]:
    """Merges the reports and returns the merged pairs and the disagreements."""
    order: list[str] = []
    values: dict[str, str] = {}
    kinds: dict[str, str] = {}
    disagreements: list[str] = []

    for path in paths:
        for key, value in _read(path):
            if key not in values:
                order.append(key)
                values[key] = value
                kinds[key] = _kind(key)
                continue
            kind = kinds[key]
            if kind == "same":
                if values[key] != value:
                    disagreements.append(
                        f"{key}: {values[key]!r} in one run, {value!r} in another — "
                        "the runs are not the same configuration"
                    )
                continue
            if not (value.lstrip("-").isdigit() and values[key].lstrip("-").isdigit()):
                continue
            if kind == "time":
                if int(value) < int(values[key]):
                    values[key] = value
            elif kind == "memory":
                if int(value) > int(values[key]):
                    values[key] = value
    return [(key, values[key]) for key in order], disagreements


def main(argv: list[str]) -> int:
    merged, disagreements = merge(argv[1:])
    for key, value in merged:
        print(f"{key}={value}")
    if disagreements:
        for line in disagreements:
            print(f"::error::{line}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
