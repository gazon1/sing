#!/usr/bin/env python3
"""Judge the consumer fixture's resolved dependency graph against the allowed set.

The Gradle task resolves the graph; this script judges it. The split is the point:
the rules are the part that can be tested, and rules that live inside a `doLast`
block cannot be tested at all — the only way to see them work is to break the build
on purpose and read the failure.

The graph arrives as JSON:

    {
      "allowedCoordinates": ["group:module", ...],
      "allowedProjectPaths": [":mvi"],
      "sourceSets": [
        {"name": "commonMain",
         "coordinates": ["project :mvi", "group:module"],
         "failures": ["<why the resolution failed>"]}
      ]
    }

The inventory is the resolved **component** graph, not the resolved artifacts.
That distinction is the point: an artifact view enumerates artifacts, and a
component that produces no artifact is invisible to it. A platform/BOM
contributes constraints and no artifact, so it is exactly such a component —
and a check built on artifacts passes over a dependency the fixture has.

Three things are a finding, and each of them is a way for the check to pass
without judging anything:

- a source set that resolved to **no component at all** — an empty graph has no
  forbidden dependency in it, so a check over one passes by accident;
- a coordinate that is **not in the allowed set** — the reach the fixture was not
  supposed to have;
- a **failure to resolve** — part of the graph could not be judged, and a
  lenient resolution reports that as a failure rather than as an exception.

Run with: python3 scripts/verify-consumer-boundary.py --graph <file> [--report <file>]
"""

from __future__ import annotations

import argparse
import json
import pathlib
import sys


def _allowed(coordinate: str, graph: dict) -> bool:
    """Is this coordinate one the fixture is allowed to reach?

    A project dependency and a module dependency are different kinds of reach, so
    they are two lists: the one project the fixture may depend on is named
    separately from the module coordinates it may pull in.
    """
    if coordinate.startswith("project "):
        return coordinate.removeprefix("project ") in graph.get("allowedProjectPaths", [])
    return coordinate in graph.get("allowedCoordinates", [])


def problems_for(graph: dict) -> list[str]:
    """The findings of a resolved graph — empty when the boundary holds."""
    problems: list[str] = []
    source_sets = graph.get("sourceSets", [])
    if not source_sets:
        # Nothing to judge is not a pass: a graph that names no source set at all
        # would clear every rule below it.
        return ["no production source set was resolved — there is no graph to judge."]

    for source_set in source_sets:
        name = source_set.get("name", "?")
        coordinates = source_set.get("coordinates", [])

        if not coordinates:
            problems.append(
                f"{name}: resolved to no component at all. A boundary check over an "
                f"empty graph passes without judging anything."
            )

        for coordinate in coordinates:
            if not _allowed(coordinate, graph):
                problems.append(f"{name}: {coordinate} is not in the allowed set")

        for failure in source_set.get("failures", []):
            problems.append(f"{name}: part of the graph did not resolve — {failure}")

    return problems


def report_lines(graph: dict) -> list[str]:
    """The account of what the fixture reached, one coordinate per line."""
    lines: list[str] = []
    for source_set in graph.get("sourceSets", []):
        name = source_set.get("name", "?")
        lines += [f"{name}\t{coordinate}" for coordinate in source_set.get("coordinates", [])]
    return lines


def _allowed_summary(graph: dict) -> str:
    allowed = list(graph.get("allowedCoordinates", []))
    allowed = [f"project {path}" for path in graph.get("allowedProjectPaths", [])] + allowed
    return ", ".join(allowed)


def _verdict(problems: list[str], graph: dict) -> str:
    return "\n".join(
        [
            "MviConsumerBoundary: the consumer fixture reaches forbidden dependencies.",
            *(f"  + {problem}" for problem in problems),
            "",
            "Allowed (docs/architecture/mvi-consumer-guide.md): " + _allowed_summary(graph),
            "",
            "A deliberate new dependency changes this list and that document in the "
            "same commit — an exception nobody wrote down is a decision nobody made.",
        ]
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--graph", required=True, help="the resolved graph, as JSON")
    parser.add_argument("--report", help="where the account of the graph is written")
    args = parser.parse_args(argv)

    graph = json.loads(pathlib.Path(args.graph).read_text(encoding="utf-8"))

    # The report is written before the verdict, so a failing run leaves the
    # evidence behind: a reader asking "what did it actually reach?" gets an
    # answer from the file, not only from the failure message.
    if args.report:
        report = pathlib.Path(args.report)
        report.parent.mkdir(parents=True, exist_ok=True)
        report.write_text("\n".join(report_lines(graph)) + "\n", encoding="utf-8")

    problems = problems_for(graph)
    if problems:
        print(_verdict(problems, graph), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
