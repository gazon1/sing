#!/usr/bin/env python3
"""Validate the selected test population against the repository's population file.

The CI workflow decides a population name and passes it here. The name must be
one of the populations declared in ``config/test-populations.properties``; an
unknown or empty name fails the run before any downstream Gradle job reads it.

The validation uses the same reader the build and the other gates use
(``workflow_gradle.load_populations``), so a broken populations file is reported
by the same code that owns its format.
"""

from __future__ import annotations

import argparse
import os
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent.parent
SCRIPTS_SRC = REPO_ROOT / "scripts" / "src"
if str(SCRIPTS_SRC) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_SRC))

import workflow_gradle as wg  # noqa: E402


def validate(selected: str, populations: dict[str, tuple[str, ...]] | None = None) -> str:
    """Return the validated population name or raise ``ValueError``."""
    if not selected:
        raise ValueError("TEST_POPULATION is empty")
    known = populations if populations is not None else wg.load_populations()
    if selected not in known:
        names = ", ".join(sorted(known))
        raise ValueError(f"unknown TEST_POPULATION={selected!r} — known ones: {names}")
    return selected


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--population",
        default=os.environ.get("TEST_POPULATION", ""),
        help="Population name (defaults to TEST_POPULATION env var).",
    )
    args = parser.parse_args(argv)

    try:
        validate(args.population)
    except RuntimeError as error:
        for line in str(error).splitlines():
            print(f"::error::{line}", file=sys.stderr)
        return 1
    except ValueError as error:
        print(f"::error::{error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
