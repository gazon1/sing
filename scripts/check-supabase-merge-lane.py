#!/usr/bin/env python3
"""check-supabase-merge-lane.py — the migration suite runs at the merge, and only there.

## Why this exists (2026-12-18)

The suite that applies the repository's migrations to a real PostgreSQL is the
most expensive check in the repository: it needs Docker, it pulls a 2.9 GB
image, and it starts five containers, one per migration chain. It used to run
in two lanes — in the quick lane of every pull request that touched a
migration, and in the JVM suite of every full run — and both of those lanes are
the everyday lanes of the development loop.

The suite is now a MERGE lane: it runs when `dev` is merged into `main`, and
nowhere else. Not on a pull request into `dev`, not on a push into `dev`, not
on the nightly run, not on a manual dispatch, and not on the pull request
`dev -> main` itself — that one has already been merged by the time the lane
runs, and the lane is the verdict on what was merged.

That is a design, and a design that is written down in a file is not a design
that survives: a workflow that loses its `types: [closed]`, a job that loses
its `merged` condition, a suite that crept back into the everyday workflow —
each of those turns the lane back into the daily cost it was removed to end,
and none of them is visible in a diff of the application.

So this check holds the arrangement in place:

- the merge workflow exists, is triggered ONLY by a closed pull request into
  `main`, and its job asks whether the pull request was merged and whether it
  came from `dev` — a lane that runs on a push into `main` would run for a
  hotfix, and a lane that runs on a pull request into `dev` would run for
  every development pull request;
- the merge workflow runs the suite — a lane that stopped running it would
  report a green merge that checked nothing;
- the ordinary workflow does NOT run the suite — the daily lanes are the ones
  that cost 2.9 GB a run, and a suite that crept back into them would cost
  that on every pull request again;
- the ordinary workflow still runs the fast static check of the migration
  corpus — the declarations PostgreSQL accepts twice are invisible to a
  server, and the lane that reads them must survive the split.

What this check does NOT check: that the suite passes. That is the merge
workflow's own verdict, and a gate that ran the suite would be a second place
that runs it — the thing this arrangement exists to prevent.

Usage:
    python3 scripts/check-supabase-merge-lane.py
    python3 scripts/check-supabase-merge-lane.py --json

Exit codes:
    0 — the suite runs at the merge of `dev` into `main`, and nowhere else
    1 — a wiring finding
    2 — a workflow could not be read
"""

from __future__ import annotations

import json
import pathlib
import sys

import click
import yaml

_SCRIPTS_SRC = str(pathlib.Path(__file__).resolve().parent / "src")
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)

from sgate.commands.base import run  # noqa: E402

CLEAN = 0
VALIDATION_FAILURE = 1
IO_ERROR = 2

ROOT = pathlib.Path(__file__).resolve().parent.parent

#: The workflow that owns the merge lane.
MERGE_WORKFLOW = ROOT / ".github" / "workflows" / "supabase-migrations.yml"

#: The workflow that owns the everyday lanes.
ORDINARY_WORKFLOW = ROOT / ".github" / "workflows" / "ci.yml"

#: The Gradle task of the migration suite.
SUITE_TASK = ":integration-tests:test"

#: The branch the merge lane merges INTO.
TARGET_BRANCH = "main"

#: The branch the merge lane merges FROM.
SOURCE_BRANCH = "dev"

#: The gate that reports the declarations PostgreSQL accepts twice. It reads
#: the corpus and costs a second, so it stays in the ordinary lanes.
CONFLICT_GATE = "scripts/check-supabase-migration-conflicts.py"

#: The events a lane that runs ONLY at the merge may be triggered by.
ALLOWED_EVENTS = ("pull_request",)


def _read(path: pathlib.Path) -> dict:
    """The workflow as a mapping, or an empty one when it cannot be read."""
    try:
        data = yaml.safe_load(path.read_text(encoding="utf-8"))
    except (OSError, yaml.YAMLError):
        return {}
    return data if isinstance(data, dict) else {}


def _triggers(workflow: dict) -> dict:
    """The trigger block of a workflow.

    YAML 1.1 reads the key `on` as the boolean `True`, and PyYAML follows it:
    the block is under the key `True` in a parsed workflow. Both spellings are
    accepted here so that the reader does not depend on which parser saw the
    file first.
    """
    for key in ("on", True, "On", "ON"):
        value = workflow.get(key)
        if isinstance(value, dict):
            return value
    return {}


def _commands(workflow: dict) -> str:
    """Every `run:` block of every job of the workflow, joined."""
    texts: list[str] = []
    for job in (workflow.get("jobs") or {}).values():
        if not isinstance(job, dict):
            continue
        for step in job.get("steps") or []:
            if isinstance(step, dict) and isinstance(step.get("run"), str):
                texts.append(step["run"])
    return "\n".join(texts)


def _conditions(workflow: dict) -> list[str]:
    """The conditions of every job of the workflow."""
    conditions: list[str] = []
    for job in (workflow.get("jobs") or {}).values():
        if isinstance(job, dict) and job.get("if") is not None:
            conditions.append(str(job.get("if")))
    return conditions


def check_merge_workflow(workflow: dict) -> list[str]:
    """The findings about the merge lane itself. Empty when it is right."""
    findings: list[str] = []
    triggers = _triggers(workflow)

    for event in triggers:
        if event not in ALLOWED_EVENTS:
            findings.append(
                f"the merge workflow is triggered by '{event}' — the suite runs at the "
                f"merge of '{SOURCE_BRANCH}' into '{TARGET_BRANCH}' and nowhere else, and a "
                f"'{event}' run is a run that happens on the everyday lanes"
            )

    pull_request = triggers.get("pull_request")
    if not isinstance(pull_request, dict):
        findings.append(
            "the merge workflow has no 'pull_request' trigger — a closed pull request "
            "into 'main' is the event that says the merge happened"
        )
    else:
        types = [str(t) for t in (pull_request.get("types") or [])]
        if types != ["closed"]:
            findings.append(
                "the merge workflow's pull_request trigger is not exactly the 'closed' "
                f"type (it names: {', '.join(types) or 'nothing'}) — the lane has to run "
                "AFTER the merge and ONLY after it: a trigger that also fires on an open "
                "pull request runs the suite before the merge, on every pull request"
            )
        branches = [str(b) for b in (pull_request.get("branches") or [])]
        if branches != [TARGET_BRANCH]:
            findings.append(
                "the merge workflow's pull_request trigger is not exactly the "
                f"'{TARGET_BRANCH}' branch (it names: "
                f"{', '.join(branches) or 'nothing'}) — a pull request into "
                f"'{SOURCE_BRANCH}' is not the merge this lane is for, and the condition "
                "alone cannot tell the two apart"
            )

    conditions = _conditions(workflow)
    if not conditions:
        findings.append(
            "the merge workflow's job carries no condition — a lane that asks nothing "
            "runs on every event it is triggered by"
        )
    else:
        joined = "\n".join(conditions)
        if "merged" not in joined:
            findings.append(
                "the merge workflow's condition does not ask whether the pull request was "
                "MERGED — a closed pull request that was closed without merging is not a "
                "merge, and the lane would run for it"
            )
        if SOURCE_BRANCH not in joined:
            findings.append(
                "the merge workflow's condition does not ask whether the pull request came "
                f"from '{SOURCE_BRANCH}' — the lane is the verdict on the merge of "
                f"'{SOURCE_BRANCH}' into '{TARGET_BRANCH}', and not on any other merge"
            )

    if SUITE_TASK not in _commands(workflow):
        findings.append(
            f"the merge workflow does not run '{SUITE_TASK}' — the lane reports a green "
            f"merge that applied nothing to a server"
        )

    return findings


def check_ordinary_workflow(workflow: dict) -> list[str]:
    """The findings about the everyday lanes. Empty when they are right."""
    findings: list[str] = []
    commands = _commands(workflow)
    if SUITE_TASK in commands:
        findings.append(
            f"the ordinary workflow runs '{SUITE_TASK}' — the suite is the merge lane's "
            f"verdict, and a workflow that runs it on every pull request pays for it on "
            f"every pull request again"
        )
    if CONFLICT_GATE not in commands:
        findings.append(
            f"the ordinary workflow does not run {CONFLICT_GATE} — the declarations "
            f"PostgreSQL accepts twice are invisible to a server, and nothing reports them"
        )
    return findings


def read_workflows(quiet: bool = False) -> tuple[int, list[str]]:
    """The verdict for the arrangement, and the findings behind it."""
    findings: list[str] = []

    if not MERGE_WORKFLOW.exists():
        findings.append(
            f"the merge workflow {MERGE_WORKFLOW.relative_to(ROOT)} does not exist — the "
            f"suite has no lane at all, and the merge is applied to nothing"
        )
    else:
        merge = _read(MERGE_WORKFLOW)
        findings.extend(check_merge_workflow(merge))

    ordinary = _read(ORDINARY_WORKFLOW)
    if not ordinary:
        findings.append(
            f"the ordinary workflow {ORDINARY_WORKFLOW.relative_to(ROOT)} could not be read"
        )
    else:
        findings.extend(check_ordinary_workflow(ordinary))

    if findings:
        click.echo(f"supabase merge lane: {len(findings)} finding(s)", err=True)
        for finding in findings:
            click.echo(f"  {finding}", err=True)
        return VALIDATION_FAILURE, findings
    if not quiet:
        click.echo(
            "supabase merge lane: the suite runs at the merge of "
            f"'{SOURCE_BRANCH}' into '{TARGET_BRANCH}', and nowhere else"
        )
    return CLEAN, findings


@click.command()
@click.option("--json", "emit_json", is_flag=True, help="Emit the verdict as JSON.")
@click.option("--quiet", is_flag=True, help="Print the findings only.")
@click.pass_context
def cli(ctx: click.Context, emit_json: bool, quiet: bool) -> None:
    """Hold the migration suite to the merge of `dev` into `main`."""
    verdict, findings = read_workflows(quiet=quiet)
    if emit_json:
        click.echo(
            json.dumps(
                {
                    "passed": verdict == CLEAN,
                    "blocking_errors": findings,
                    "violations": [
                        {"rule": "supabase-merge-lane", "message": finding}
                        for finding in findings
                    ],
                },
                ensure_ascii=False,
            )
        )
    raise ctx.exit(verdict)


if __name__ == "__main__":
    raise SystemExit(run(cli))
