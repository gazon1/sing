#!/usr/bin/env python3
"""check-supabase-merge-lane.py — the migration suite guards the merge, and only it.

## Why this exists (2026-12-18)

The suite that applies the repository's migrations to a real PostgreSQL is the
most expensive check in the repository: it needs Docker, it pulls a 2.9 GB
image, and it starts five containers, one per migration chain. It used to run
in two lanes — in the quick lane of every pull request that touched a
migration, and in the JVM suite of every full run — and both of those lanes are
the everyday lanes of the development loop.

The suite is now a MERGE lane: it runs on the pull request that merges `dev`
into `main`, and nowhere else. Not on a pull request into `dev`, not on a
push into `dev`, not on the nightly run, not on a manual dispatch.

It runs BEFORE the merge, and it BLOCKS it: the check is a required status
context on `main`, so a merge that carries a broken migration does not happen
until the server has applied the chain and said it applies. A lane that ran
after the merge could only report on a merge that had already happened.

That is a design, and a design that is written down in a file is not a design
that survives: a workflow that lost its trigger, a job that lost its `dev`
question, a lane that slipped to `types: [closed]` (after the merge, where it
can no longer block anything), a suite that crept back into the everyday
workflow — each of those turns the lane back into the daily cost it was
removed to end, or into a verdict that arrives too late to be worth anything,
and none of them is visible in a diff of the application.

So this check holds the arrangement in place:

- the merge workflow exists, is triggered ONLY by a pull request into `main`,
  and its job asks whether the pull request came from `dev` — a lane that runs
  on a push into `main` would run for a hotfix, and a lane that runs on a pull
  request into `dev` would run for every development pull request;
- the merge workflow runs BEFORE the merge: it does not fire on `closed` and
  does not ask whether the pull request was merged. A lane that fires after
  the merge reports on a merge that has already landed;
- the merge workflow runs the suite — a lane that stopped running it would
  report a green merge that checked nothing;
- the ordinary workflow does NOT run the suite — the daily lanes are the ones
  that cost 2.9 GB a run, and a suite that crept back into them would cost
  that on every pull request again.

What this check does NOT check: that the suite passes. That is the merge
workflow's own verdict, and a gate that ran the suite would be a second place
that runs it — the thing this arrangement exists to prevent.

Usage:
    python3 scripts/check-supabase-merge-lane.py
    python3 scripts/check-supabase-merge-lane.py --json

Exit codes:
    0 — the suite guards the merge of `dev` into `main`, and nowhere else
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

#: The events a lane that guards ONLY the merge may be triggered by.
ALLOWED_EVENTS = ("pull_request",)

#: The pull-request events that happen BEFORE the merge. `closed` is not one
#: of them: a lane that fires on `closed` runs after the merge, and a verdict
#: that arrives after the merge cannot block it.
PRE_MERGE_TYPES = ("opened", "synchronize", "reopened", "ready_for_review")

#: The events that happen AFTER the merge. A lane that fires on one of them
#: reports on a merge that has already landed.
POST_MERGE_TYPES = ("closed",)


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
                f"the merge workflow is triggered by '{event}' — the suite guards the "
                f"merge of '{SOURCE_BRANCH}' into '{TARGET_BRANCH}' and nowhere else, and a "
                f"'{event}' run is a run that happens on the everyday lanes"
            )

    pull_request = triggers.get("pull_request")
    if not isinstance(pull_request, dict):
        findings.append(
            "the merge workflow has no 'pull_request' trigger — the pull request into "
            "'main' is the event that can still be refused"
        )
    else:
        types = [str(t) for t in (pull_request.get("types") or [])]
        post = [t for t in types if t in POST_MERGE_TYPES]
        if post:
            findings.append(
                "the merge workflow's pull_request trigger fires on "
                f"'{', '.join(post)}' — that is an event that happens AFTER the merge, "
                "and a verdict that arrives after the merge cannot block it. The lane "
                "guards the merge, so it fires on the events that happen before it"
            )
        if not types:
            findings.append(
                "the merge workflow's pull_request trigger names no types — it would "
                "fire on every action of the pull request, and a lane that fires on "
                "every action is a lane that runs when nobody asked for it"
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
        if "merged" in joined:
            findings.append(
                "the merge workflow's condition asks whether the pull request was MERGED "
                "— that question can only be answered after the merge, and the lane "
                "guards the merge, so it runs before it"
            )
        if SOURCE_BRANCH not in joined:
            findings.append(
                "the merge workflow's condition does not ask whether the pull request came "
                f"from '{SOURCE_BRANCH}' — the lane guards the merge of "
                f"'{SOURCE_BRANCH}' into '{TARGET_BRANCH}', and not on any other merge"
            )

    if SUITE_TASK not in _commands(workflow):
        findings.append(
            f"the merge workflow does not run '{SUITE_TASK}' — the lane guards a merge "
            f"that applied nothing to a server"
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
            "supabase merge lane: the suite guards the merge of "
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
