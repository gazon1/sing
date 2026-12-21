#!/usr/bin/env python3
"""check-sync-json-removal.py — the gate that lets the JSON sync client go.

## What this checks

The application may stop speaking JSON to the server only after the Protobuf
wire has proven itself in production. This script reads the rollout state
from `config/sync-rollout-state.json` and decides one thing: is the JSON sync
client allowed to be gone?

Two cases:

1. The JSON client is still in the tree. Nothing to enforce — the gate
   passes and says so. The JSON client is the fallback while the binary
   ingress is not deployed everywhere.
2. The JSON client is gone. Then the rollout state must prove the removal:
   the Protobuf traffic share is at least 0.99, the Protobuf failure rate is
   at most 0.01, and the support window for the old clients has ended. A
   missing number is not a passed number: `null` fails the gate.

## Why a gate and not a checklist

Deleting the JSON client is the one change in the Protobuf sync work that
cannot be undone by a rollback of the wire alone: without it the application
has no way back to the server. The gate makes that irreversible step depend
on measured numbers instead of on somebody's mood on a Monday.

## Usage

    python3 scripts/check-sync-json-removal.py [--state <path>]

Exit code 0 — the removal is either not proposed or justified.
Exit code 1 — the JSON client is gone and the rollout state does not justify
the removal.
"""

from __future__ import annotations

import argparse
import json
import sys
from datetime import datetime, timezone
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_STATE = REPO_ROOT / "config" / "sync-rollout-state.json"

MIN_TRAFFIC_SHARE = 0.99
MAX_FAILURE_RATE = 0.01


def parse_moment(value: object) -> datetime | None:
    """Parse an ISO-8601 timestamp, or return None when it is not one."""
    if not isinstance(value, str) or not value.strip():
        return None
    text = value.strip().replace("Z", "+00:00")
    try:
        moment = datetime.fromisoformat(text)
    except ValueError:
        return None
    if moment.tzinfo is None:
        moment = moment.replace(tzinfo=timezone.utc)
    return moment


def read_state(path: Path) -> dict:
    if not path.is_file():
        print(f"::error::the rollout state is missing: {path}")
        raise SystemExit(1)
    try:
        state = json.loads(path.read_text(encoding="utf-8"))
    except json.JSONDecodeError as error:
        print(f"::error::the rollout state is not valid JSON: {error}")
        raise SystemExit(1) from error
    if not isinstance(state, dict):
        print("::error::the rollout state must be a JSON object")
        raise SystemExit(1)
    return state


def json_client_present(state: dict, repo_root: Path) -> bool:
    relative = state.get("jsonSyncClient")
    if not isinstance(relative, str) or not relative.strip():
        print("::error::the rollout state must name the JSON sync client in 'jsonSyncClient'")
        raise SystemExit(1)
    return (repo_root / relative).is_file()


def unmet(state: dict, now: datetime) -> list[str]:
    """Return the reasons why the JSON client may not go yet."""
    reasons: list[str] = []

    share = state.get("protobufTrafficShare")
    if not isinstance(share, (int, float)) or isinstance(share, bool):
        reasons.append("the Protobuf traffic share is not measured yet")
    elif share < MIN_TRAFFIC_SHARE:
        reasons.append(
            f"the Protobuf traffic share is {share}, below the required {MIN_TRAFFIC_SHARE}"
        )

    failure = state.get("protobufFailureRate")
    if not isinstance(failure, (int, float)) or isinstance(failure, bool):
        reasons.append("the Protobuf failure rate is not measured yet")
    elif failure > MAX_FAILURE_RATE:
        reasons.append(
            f"the Protobuf failure rate is {failure}, above the allowed {MAX_FAILURE_RATE}"
        )

    ends_at = parse_moment(state.get("supportWindowEndsAt"))
    if ends_at is None:
        reasons.append("the support window for the old clients has no end date")
    elif ends_at > now:
        reasons.append(
            f"the support window for the old clients ends at {ends_at.isoformat()}, not yet"
        )

    return reasons


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state", default=str(DEFAULT_STATE), help="path to the rollout state")
    parser.add_argument("--repo-root", default=str(REPO_ROOT), help="the repository root")
    args = parser.parse_args(argv)

    state = read_state(Path(args.state))
    repo_root = Path(args.repo_root)
    now = datetime.now(timezone.utc)

    if json_client_present(state, repo_root):
        print("The JSON sync client is still in the tree — the removal gate is not armed.")
        return 0

    reasons = unmet(state, now)
    if reasons:
        print("::error::the JSON sync client is gone, but the rollout state does not justify it:")
        for reason in reasons:
            print(f"  - {reason}")
        return 1

    print("The JSON sync client is gone, and the rollout state justifies the removal.")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
