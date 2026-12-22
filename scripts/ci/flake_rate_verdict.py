#!/usr/bin/env python3
"""Read flake-rate verdict files and render CI issue content.

The flake-rate workflow stores its measurement verdict as JSON. This helper owns
the small read/render operations that used to live as inline Python in the
workflow: selecting a field for shell decisions and rendering issue bodies.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path


def load_verdict(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def cmd_field(args: argparse.Namespace) -> int:
    try:
        verdict = load_verdict(Path(args.file))
    except Exception:
        if args.default is None:
            raise
        print(args.default)
        return 0
    value = verdict.get(args.field, args.default)
    if value is None:
        raise SystemExit(f"missing field {args.field!r} in {args.file}")
    if isinstance(value, list):
        print("\n".join(str(item) for item in value))
    else:
        print(value)
    return 0


def cmd_issue_body(args: argparse.Namespace) -> int:
    verdict = {}
    try:
        verdict = load_verdict(Path(args.file))
    except Exception:
        verdict = {}

    if args.kind == "found":
        ids = verdict.get("unacknowledged") or []
        lines = [
            "The nightly flake-rate measurement found **unacknowledged** flaky tests.",
            "",
            "Unacknowledged (not in `config/docs/flaky-baseline.txt`):",
            "",
            "```",
            *[str(item) for item in ids],
            "```",
            "",
            "Either the nondeterminism is understood — acknowledge it in `config/docs/flaky-baseline.txt` with the reason — or it is a real failure, and the fix belongs in the code, not the file.",
            "",
            f"Run: {args.run_url}",
        ]
    else:
        reason = verdict.get("reason") or "the measuring script did not produce a verdict"
        lines = [
            "The nightly flake-rate measurement **did not complete**.",
            "",
            f"Reason: {reason}",
            "",
            "No flake rate was measured, so this run says nothing about the suite's flakiness. The measurement has to run before its verdict means anything.",
            "",
            f"Run: {args.run_url}",
        ]
    Path(args.output).write_text("\n".join(lines) + "\n", encoding="utf-8")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    field = sub.add_parser("field", help="Print a field from the verdict JSON.")
    field.add_argument("--file", required=True)
    field.add_argument("--field", required=True)
    field.add_argument("--default")
    field.set_defaults(func=cmd_field)

    body = sub.add_parser("issue-body", help="Render a flake issue body markdown file.")
    body.add_argument("--file", required=True)
    body.add_argument("--kind", choices=["found", "broken"], required=True)
    body.add_argument("--run-url", required=True)
    body.add_argument("--output", required=True)
    body.set_defaults(func=cmd_issue_body)

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    raise SystemExit(main())
