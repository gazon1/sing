#!/usr/bin/env python3
"""Select the CI test population for the current GitHub event.

The decision is made once in the ``changes`` job and consumed by every
downstream job. This script owns the event-to-population policy so the rule is
testable outside a workflow string.

Inputs come from environment variables:
  EVENT_NAME, PR_BASE, PR_HEAD, PUSH_BRANCH, MANUAL_POPULATION, GITHUB_OUTPUT
"""

from __future__ import annotations

import argparse
import os
import re
import sys

POPULATION_NAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_-]*$")


def select_population(
    *,
    event_name: str,
    pr_base: str = "",
    pr_head: str = "",
    push_branch: str = "",
    manual_population: str = "",
) -> str:
    """Return the selected population name or raise ``ValueError``."""
    if event_name == "schedule":
        return "full"

    if event_name == "workflow_dispatch":
        if not manual_population:
            raise ValueError("workflow_dispatch requires an explicit test population")
        if not POPULATION_NAME.fullmatch(manual_population):
            raise ValueError("invalid test population name — expected [A-Za-z0-9][A-Za-z0-9_-]*")
        return manual_population

    if event_name == "push":
        if push_branch in {"dev", "main"}:
            return "fast"
        raise ValueError(f"unexpected push branch {push_branch!r} — expected dev or main")

    if event_name == "pull_request":
        if not pr_base or not pr_head or pr_base == pr_head:
            raise ValueError(
                f"unexpected pull_request branch pair {pr_base!r} -> {pr_head!r}"
            )
        if pr_base == "main":
            return "full"
        if pr_base == "dev":
            return "fast"
        raise ValueError(f"unexpected pull_request base {pr_base!r} — expected dev or main")

    raise ValueError(f"unsupported event {event_name!r}")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--github-output", default=os.environ.get("GITHUB_OUTPUT", ""))
    args = parser.parse_args(argv)

    try:
        population = select_population(
            event_name=os.environ.get("EVENT_NAME", ""),
            pr_base=os.environ.get("PR_BASE", ""),
            pr_head=os.environ.get("PR_HEAD", ""),
            push_branch=os.environ.get("PUSH_BRANCH", ""),
            manual_population=os.environ.get("MANUAL_POPULATION", ""),
        )
    except ValueError as error:
        print(f"::error::{error}", file=sys.stderr)
        return 1

    if not args.github_output:
        print("::error::GITHUB_OUTPUT is required", file=sys.stderr)
        return 1
    with open(args.github_output, "a", encoding="utf-8") as handle:
        handle.write(f"TEST_POPULATION={population}\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
