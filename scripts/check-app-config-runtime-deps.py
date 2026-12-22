#!/usr/bin/env python3
"""check-app-config-runtime-deps.py — no Pkl artifact reaches a runtime.

The application configuration is evaluated at BUILD time. The Pkl tools are on
the classpath of a task and on the classpath of nothing else — and the claim
that nothing else is worth a report, not a promise: a Pkl artifact in the
runtime graph of the Android or the Desktop application would put an
evaluator and a parser into a shipped artifact, and no test would notice.

So the check reads the runtime dependency reports of the build:

* :shared — the library both applications consume, on both of its targets;
* :androidApp — the Android application;
* :desktopApp — the Desktop application.

Each report is written under build/, so CI can publish it as the evidence it
is, and the check fails when a report names a Pkl artifact.

Usage:
    python3 scripts/check-app-config-runtime-deps.py [--gradle ./gw]

Exit code is 1 when a report names a Pkl artifact or a report cannot be
produced.
"""

from __future__ import annotations

import argparse
import pathlib
import subprocess
import sys

#: The runtime graphs that have to stay free of Pkl.
REPORTS: tuple[tuple[str, str], ...] = (
    ("shared", "jvmRuntimeClasspath"),
    ("shared", "androidRuntimeClasspath"),
    ("androidApp", "releaseRuntimeClasspath"),
    ("desktopApp", "runtimeClasspath"),
)

#: The strings that mean a Pkl artifact is in the graph.
#
#: The group is org.pkl-lang; the artifacts are pkl-tools, pkl-core, pkl-cli
#: and pkl-codegen-kotlin. The matcher is deliberately broad: a check that
#: misses a name is worse than a check that reads a word.
PACKAGE_MARKERS: tuple[str, ...] = (
    "org.pkl-lang",
    "pkl-tools",
    "pkl-core",
    "pkl-cli",
    "pkl-codegen-kotlin",
)


def report_path(root: pathlib.Path, module: str, configuration: str) -> pathlib.Path:
    """Where the report of one runtime graph is written."""
    return root / "build/app-config-runtime-deps" / f"{module}-{configuration}.txt"


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument(
        "--gradle", default="./gw", help="The Gradle wrapper to run the reports with."
    )
    args = parser.parse_args(argv)

    root = pathlib.Path(__file__).resolve().parent.parent
    failures: list[str] = []

    for module, configuration in REPORTS:
        destination = report_path(root, module, configuration)
        destination.parent.mkdir(parents=True, exist_ok=True)
        command = [
            args.gradle,
            f":{module}:dependencies",
            "--configuration",
            configuration,
            "--console=plain",
        ]
        result = subprocess.run(  # noqa: S603 — the command is built here, from arguments
            command,
            cwd=str(root),
            capture_output=True,
            text=True,
            check=False,
        )
        destination.write_text(result.stdout + result.stderr, encoding="utf-8")
        if result.returncode != 0:
            failures.append(f":{module}:{configuration} — the report could not be produced")
            continue
        found = [marker for marker in PACKAGE_MARKERS if marker in result.stdout]
        if found:
            failures.append(
                f":{module}:{configuration} — the runtime graph names {', '.join(found)}"
            )
        else:
            print(f"ok   :{module}:{configuration} — no Pkl artifact (report: {destination})")

    if failures:
        for failure in failures:
            print(f"FAIL {failure}", file=sys.stderr)
        return 1
    print(f"all {len(REPORTS)} runtime graphs are free of Pkl artifacts")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
